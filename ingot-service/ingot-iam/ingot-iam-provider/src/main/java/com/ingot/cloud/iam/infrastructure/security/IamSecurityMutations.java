package com.ingot.cloud.iam.infrastructure.security;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Supplier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import com.ingot.cloud.iam.infrastructure.persistence.AccountCredentialRepository;
import com.ingot.framework.commons.model.security.*;
import com.ingot.framework.security.account.domain.port.outbound.AccountMutationPort;
import com.ingot.framework.security.oauth2.server.authorization.SecurityMutationTransport;
import com.ingot.framework.tenant.TenantContextHolder;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;

/**
 * <p>先登记意图、再持久阻断、最后执行IAM本地事务。RPC不处于任何IAM行锁或业务事务内。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
public class IamSecurityMutations implements AccountMutationPort, com.ingot.cloud.iam.domain.security.SecurityMutationResults {
    static final int LEASE_SECONDS = 60;
    private static final int DEADLINE_SECONDS = 120;
    static final int BATCH = 100;
    /** 有界收敛周期，毫秒。 */
    public static final long RECONCILE_MILLIS = 1000;
    private final JdbcTemplate jdbc;
    private final IamMutationStorageGuard guard;
    private final TransactionTemplate transactions;
    private final SecurityMutationTransport peer;
    private final AccountCredentialRepository accounts;
    private final ThreadLocal<SecurityMutationRequest> active = new ThreadLocal<>();
    /** 所有本地记录与业务变更使用同一个IAM事务管理器。 */
    public IamSecurityMutations(JdbcTemplate jdbc, PlatformTransactionManager manager,
            SecurityMutationTransport peer, AccountCredentialRepository accounts, IamMutationStorageGuard guard) {
        this.jdbc = jdbc; this.guard = guard; this.peer = peer; this.accounts = accounts;
        transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transactions.setTimeout(DEADLINE_SECONDS);
    }
    /** 嵌套用例只可加入同一账号、账号域和变更类型，不能在旧事务中临时发起Auth RPC。 */
    @Override public <T> T execute(Long id, UserTypeEnum userType, SecurityMutationType type, Supplier<T> action) {
        var current = active.get();
        if (current != null) {
            if (!current.accountId().equals(id) || current.userType() != userType || current.type() != type
                    || !TransactionSynchronizationManager.isActualTransactionActive()) throw unavailable();
            return action.get();
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw unavailable();
        Long tenant = tenantScope();
        if (userType != UserTypeEnum.ADMIN) throw unavailable();
        var account = accounts.findById(id).orElseThrow(IamSecurityMutations::unavailable);
        SecurityMutationRequest request = prepare(id, userType, tenant, account.version(), type);
        try {
            // 丢失此回包时绝不进入业务写入；Auth已提交的阻断由结果查询可靠收敛。
            peer.block(request);
            return apply(request, 1, action);
        } catch (RuntimeException | Error failure) {
            try { rollback(request); } catch (RuntimeException unknown) { /* 结果不确定保留PREPARED，由持久任务收敛。 */ }
            throw failure;
        }
    }
    /** 本次正式范围撤销已在Auth阻断事务完成，旧提交后RPC不得代替该事实。 */
    public boolean enlisted(Long id) { var value = active.get(); return value != null && value.accountId().equals(id); }
    SecurityMutationRequest prepare(Long id, UserTypeEnum userType, Long tenant, Long version, SecurityMutationType type) {
        return inStorage(() -> {
            rejectPending(id, userType);
            return insertIntent(id, userType, tenant, version, type);
        });
    }

    <T> T inStorage(Supplier<T> action) {
        return transactions.execute(status -> {
            guard.verify();
            return action.get();
        });
    }

    long lockVersion(long accountId) {
        return accounts.lockVersion(accountId);
    }

    private void rejectPending(Long id, UserTypeEnum type) {
        if (!jdbc.queryForList("SELECT pending_auto_lock_id FROM fw_security_account_lock_state "
                + "WHERE user_id=? AND user_type=? AND pending_auto_lock_id IS NOT NULL",
                String.class, id, type.getValue()).isEmpty()) throw unavailable();
    }

    SecurityMutationRequest insertIntent(Long id, UserTypeEnum userType, Long tenant, Long version, SecurityMutationType type) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw unavailable();
        Instant now = now(), deadline = now.plusSeconds(DEADLINE_SECONDS);
        String operation = UUID.randomUUID().toString();
        String digest = digest(operation + "|" + id + "|" + userType.getValue() + "|" + tenant + "|" + version + "|" + type.getValue() + "|" + deadline);
        var request = new SecurityMutationRequest(operation, id, userType, tenant, version, type, digest, deadline);
        jdbc.update("INSERT INTO iam_security_mutation (id,account_id,user_type,tenant_id,expected_version,mutation_type,request_digest,status,lease_fence,lease_until,deadline,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                operation, id, userType.getValue(), tenant, version, type.getValue(), digest, SecurityMutationStatus.PREPARED.getValue(),
                1L, timestamp(now.plusSeconds(LEASE_SECONDS)), timestamp(deadline), timestamp(now), timestamp(now));
        return request;
    }
    <T> T apply(SecurityMutationRequest request, long fence, Supplier<T> action) {
        return apply(request, fence, false, action);
    }

    void applyAutoLock(SecurityMutationResult claim, Supplier<Runnable> lockAction) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw unavailable();
        peer.block(claim.request());
        // RPC 结束后、进入应用事务前取最终锁定时长。
        var action = lockAction.get();
        apply(claim.request(), claim.fence(), true, () -> {
            action.run();
            return null;
        });
    }

    private <T> T apply(SecurityMutationRequest request, long fence, boolean automatic, Supplier<T> action) {
        try {
            active.set(request);
            return transactions.execute(status -> {
                guard.verify();
                SecurityMutationResult current = read(request.id(), true);
                requireSame(current, request);
                Instant now = now();
                var lease = jdbc.queryForObject("SELECT lease_until FROM iam_security_mutation WHERE id=?", LocalDateTime.class, request.id());
                if (current.status() != SecurityMutationStatus.PREPARED || current.fence() != fence
                        || !request.deadline().isAfter(now) || lease == null || !lease.toInstant(ZoneOffset.UTC).isAfter(now)) throw unavailable();
                // 本行锁与业务写入一直持有到同一COMMIT；过期任务只能等待，不能误判在途事务。
                update(request.id(), SecurityMutationStatus.APPLYING, fence);
                if (lockVersion(request.accountId()) != request.expectedVersion()) throw unavailable();
                if (automatic) {
                    // 清引用、锁定、终态同事务，任一步失败都恢复原引用。
                    if (request.type() != SecurityMutationType.LOCK || jdbc.update(
                            "UPDATE fw_security_account_lock_state SET pending_auto_lock_id=NULL "
                                    + "WHERE user_id=? AND user_type=? AND pending_auto_lock_id=? AND locked=0",
                            request.accountId(), request.userType().getValue(), request.id()) != 1) throw unavailable();
                } else {
                    rejectPending(request.accountId(), request.userType());
                }
                T value = action.get();
                if (automatic && !Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT locked AND pending_auto_lock_id IS NULL FROM fw_security_account_lock_state "
                                + "WHERE user_id=? AND user_type=?", Boolean.class,
                        request.accountId(), request.userType().getValue()))) throw unavailable();
                if (!request.deadline().isAfter(now())) throw unavailable();
                update(request.id(), SecurityMutationStatus.COMMITTED, fence);
                return value;
            });
        } finally { active.remove(); }
    }
    void rollback(SecurityMutationRequest request) {
        transactions.executeWithoutResult(status -> {
            guard.verify();
            var current = read(request.id(), true); requireSame(current, request);
            if (!current.terminal()) update(request.id(), SecurityMutationStatus.ROLLED_BACK, Math.addExact(current.fence(), 1));
        });
    }
    /** 只读结果必须与请求固定元数据完全一致，不把不存在/故障伪装成回滚。 */
    public SecurityMutationResult result(SecurityMutationRequest request) {
        return transactions.execute(status -> {
            guard.verify();
            var value = read(request.id(), false); requireSame(value, request); return value;
        });
    }
    /** 两节点可竞争；锁定意图后重验租约，原执行者随后必须通过fence检查。 */
    public void reconcile() {
        List<String> ids;
        try {
            ids = transactions.execute(status -> { guard.verify(); return jdbc.queryForList("SELECT id FROM iam_security_mutation WHERE status=? AND lease_until<=UTC_TIMESTAMP(6) "
                    + "AND NOT EXISTS (SELECT 1 FROM fw_security_account_lock_state l WHERE l.pending_auto_lock_id=iam_security_mutation.id) "
                    + "ORDER BY lease_until,id LIMIT ?",
                    String.class, SecurityMutationStatus.PREPARED.getValue(), BATCH); });
        } catch (RuntimeException unavailable) { return; }
        for (String id : ids) {
            try {
                transactions.executeWithoutResult(status -> {
                    guard.verify();
                    var value = read(id, true);
                    Instant lease = jdbc.queryForObject("SELECT lease_until FROM iam_security_mutation WHERE id=?", LocalDateTime.class, id).toInstant(ZoneOffset.UTC);
                    if (!value.terminal() && !lease.isAfter(now())) update(id, SecurityMutationStatus.ROLLED_BACK, Math.addExact(value.fence(), 1));
                });
            } catch (RuntimeException unknown) { /* 下轮重试，Auth保持阻断。 */ }
        }
    }
    SecurityMutationResult read(String id, boolean lock) {
        var rows = jdbc.query("SELECT * FROM iam_security_mutation WHERE id=?" + (lock ? " FOR UPDATE" : ""), (rs, index) -> {
            var request = new SecurityMutationRequest(rs.getString("id"), rs.getLong("account_id"), UserTypeEnum.getEnum(rs.getString("user_type")),
                    rs.getLong("tenant_id"), rs.getLong("expected_version"), SecurityMutationType.getEnum(rs.getString("mutation_type")),
                    rs.getString("request_digest"), rs.getObject("deadline", LocalDateTime.class).toInstant(ZoneOffset.UTC));
            return new SecurityMutationResult(request, SecurityMutationStatus.getEnum(rs.getString("status")), rs.getLong("lease_fence"));
        }, id);
        if (rows.size() != 1) throw unavailable();
        return rows.getFirst();
    }
    void update(String id, SecurityMutationStatus status, long fence) {
        if (jdbc.update("UPDATE iam_security_mutation SET status=?,lease_fence=?,updated_at=UTC_TIMESTAMP(6) WHERE id=?", status.getValue(), fence, id) != 1) throw unavailable();
    }
    private void requireSame(SecurityMutationResult result, SecurityMutationRequest request) {
        if (!request.equals(result.request())) throw unavailable();
    }
    Long tenantScope() {
        var authentication = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof com.ingot.framework.security.core.userdetails.InUser user
                && user.getAuthorizationContext() != null) {
            var context = user.getAuthorizationContext();
            return context.domain() == com.ingot.framework.commons.model.iam.AuthorizationDomain.PLATFORM
                    ? com.ingot.framework.commons.constants.RedisKeyConstants.OnlineToken.indexTenantId(null) : Long.valueOf(context.tenantId());
        }
        // 系统锁定任务沿用其受信任事件的租户范围；平台无租户使用既有索引哨兵值。
        return com.ingot.framework.commons.constants.RedisKeyConstants.OnlineToken.indexTenantId(TenantContextHolder.get());
    }
    Instant now() { return jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class).toInstant(ZoneOffset.UTC); }
    static LocalDateTime timestamp(Instant value) { return LocalDateTime.ofInstant(value.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC); }
    private static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    static DataAccessResourceFailureException unavailable() { return new DataAccessResourceFailureException("IAM security mutation state is unavailable"); }
}
