package com.ingot.cloud.iam.infrastructure.security;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.function.BooleanSupplier;

import com.ingot.framework.commons.model.security.SecurityMutationResult;
import com.ingot.framework.commons.model.security.SecurityMutationStatus;
import com.ingot.framework.commons.model.security.SecurityMutationType;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.account.domain.model.AccountSecurityEvent;
import com.ingot.framework.security.account.domain.model.enums.LockReason;
import com.ingot.framework.security.account.domain.port.inbound.LockAccountUseCase;
import com.ingot.framework.security.account.domain.port.outbound.AccountFailureTransactions;
import com.ingot.framework.security.account.domain.service.AccountLockoutPolicyLoader;
import com.ingot.framework.tenant.TenantContextHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static com.ingot.cloud.iam.infrastructure.security.IamSecurityMutations.*;

/**
 * IAM 账号失败计数与锁定意图共用本地事务。先持久化，释放行锁后才发起 Auth 阻断。
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IamAutoLocks implements AccountFailureTransactions {
    private final JdbcTemplate jdbc;
    private final IamSecurityMutations mutations;
    private final AccountLockoutPolicyLoader policies;
    private final LockAccountUseCase locker;

    /** 内部登录通知的来源租户优先，二次确认从已认证主体取值。 */
    @Override
    public void record(AccountSecurityEvent event, BooleanSupplier count, Runnable localLock) {
        if (event.getUserType() != UserTypeEnum.ADMIN
                || TransactionSynchronizationManager.isActualTransactionActive()) throw unavailable();
        var tenant = event.getTenantId() == null ? mutations.tenantScope() : event.getTenantId();
        var claim = mutations.inStorage(() -> {
            long version = mutations.lockVersion(event.getUserId());
            if (!count.getAsBoolean()) return null;
            return install(event.getUserId(), tenant, version, null);
        });
        if (claim != null) dispatch(claim);
    }

    private SecurityMutationResult install(long id, long tenant, long version, String previous) {
        var request = mutations.insertIntent(id, UserTypeEnum.ADMIN, tenant, version, SecurityMutationType.LOCK);
        if (jdbc.update("UPDATE fw_security_account_lock_state SET pending_auto_lock_id=? "
                        + "WHERE user_id=? AND user_type=? AND locked=0 AND pending_auto_lock_id <=> ?",
                request.id(), id, UserTypeEnum.ADMIN.getValue(), previous) != 1) throw unavailable();
        return new SecurityMutationResult(request, SecurityMutationStatus.PREPARED, 1);
    }

    private void dispatch(SecurityMutationResult claim) {
        var request = claim.request();
        Long previous = TenantContextHolder.get();
        try {
            TenantContextHolder.set(request.tenantId());
            mutations.applyAutoLock(claim, () -> {
                var policy = policies.getLockoutPolicy(request.userType());
                if (policy == null || !policy.enabled() || policy.lockDurationMinutes() < 0
                        || (policy.userType() != null && policy.userType() != request.userType())) throw unavailable();
                return () -> locker.lockAutomatically(request.accountId(), request.userType(),
                        LockReason.LOGIN_FAIL_EXCEED, policy.lockDurationMinutes() == 0 ? null : policy.lockDurationMinutes(),
                        request.tenantId());
            });
        } catch (RuntimeException unknown) {
            // 错误应答前已提交计数。仅重试既有意图，不重放失败通知或释放阻断。
            log.warn("自动锁定待重试，代次={}，错误类型={}", claim.fence(), unknown.getClass().getSimpleName());
            reschedule(claim);
        } finally {
            TenantContextHolder.set(previous);
        }
    }

    private void reschedule(SecurityMutationResult claim) {
        try {
            mutations.inStorage(() -> {
                long delay = 1L << Math.min(5L, claim.fence());
                return jdbc.update("UPDATE iam_security_mutation SET lease_until=LEAST(deadline,"
                                + "TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(6))) WHERE id=? AND status=? AND lease_fence=?",
                        delay, claim.request().id(), SecurityMutationStatus.PREPARED.getValue(), claim.fence());
            });
        } catch (RuntimeException unknown) {
            log.warn("自动锁定无法调整重试时间，将按原租约恢复");
        }
    }

    /** 普通意图按原规则过期。待锁定意图由本入口独占收敛，批次与租约均有界。 */
    @Scheduled(fixedDelay = RECONCILE_MILLIS)
    public void reconcile() {
        mutations.reconcile();
        var ids = mutations.inStorage(() -> jdbc.queryForList("""
                SELECT m.id FROM fw_security_account_lock_state l
                JOIN iam_security_mutation m ON l.pending_auto_lock_id=m.id
                WHERE l.pending_auto_lock_id IS NOT NULL AND m.lease_until<=UTC_TIMESTAMP(6)
                ORDER BY m.lease_until,m.id LIMIT ?
                """, String.class, BATCH));
        for (String id : ids) {
            try {
                var claim = mutations.inStorage(() -> claim(id));
                if (claim != null) dispatch(claim);
            } catch (RuntimeException unknown) {
                log.warn("自动锁定收敛失败，错误类型={}", unknown.getClass().getSimpleName());
            }
        }
    }

    private SecurityMutationResult claim(String id) {
        var old = mutations.read(id, true);
        var request = old.request();
        if (request.type() != SecurityMutationType.LOCK || request.userType() != UserTypeEnum.ADMIN) throw unavailable();
        Instant now = mutations.now();
        var lease = jdbc.queryForObject("SELECT lease_until FROM iam_security_mutation WHERE id=?",
                LocalDateTime.class, id);
        if (lease == null || lease.toInstant(ZoneOffset.UTC).isAfter(now)) return null;
        long version = mutations.lockVersion(request.accountId());
        var rows = jdbc.queryForList("SELECT last_failed_at FROM fw_security_account_lock_state "
                        + "WHERE user_id=? AND user_type=? AND pending_auto_lock_id=? AND locked=0 FOR UPDATE",
                LocalDateTime.class, request.accountId(), request.userType().getValue(), id);
        if (rows.isEmpty()) return null;
        if (rows.getFirst() == null || rows.getFirst().toInstant(ZoneOffset.UTC).plusSeconds(120).isBefore(now)) {
            log.error("自动锁定等待已超过两分钟，请检查 Auth 阻断与账号策略");
        }
        if (old.status() == SecurityMutationStatus.ROLLED_BACK) {
            return install(request.accountId(), request.tenantId(), version, id);
        }
        if (old.status() != SecurityMutationStatus.PREPARED) throw unavailable();
        long fence = Math.addExact(old.fence(), 1);
        if (!request.deadline().isAfter(now)) {
            mutations.update(id, SecurityMutationStatus.ROLLED_BACK, fence);
            return install(request.accountId(), request.tenantId(), version, id);
        }
        // 同一 ID 在新代次下幂等续做。旧代次的迟到应答不能越过 apply 的行锁检查。
        jdbc.update("UPDATE iam_security_mutation SET lease_fence=?,lease_until=LEAST(deadline,?),"
                + "updated_at=UTC_TIMESTAMP(6) WHERE id=?", fence, timestamp(now.plusSeconds(LEASE_SECONDS)), id);
        return new SecurityMutationResult(request, SecurityMutationStatus.PREPARED, fence);
    }
}
