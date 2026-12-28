package com.ingot.framework.security.account.domain.service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.account.domain.model.AccountSecurityEvent;
import com.ingot.framework.security.account.domain.model.LockState;
import com.ingot.framework.security.account.domain.model.LockoutPolicy;
import com.ingot.framework.security.account.domain.model.enums.LockReason;
import com.ingot.framework.security.account.domain.port.inbound.LockAccountUseCase;
import com.ingot.framework.security.account.domain.port.outbound.AccountFailureTransactions;
import com.ingot.framework.security.account.domain.port.outbound.LockStatePort;
import com.ingot.framework.security.account.domain.port.outbound.SecurityEventPort;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 登录与二次确认共用同一失败窗口。策略在事务外读取，锁行内决定唯一的越阈边沿。
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class AccountFailureService {
    private final LockStatePort locks;
    private final SecurityEventPort events;
    private final LockAccountUseCase locker;
    private final AccountLockoutPolicyLoader policies;
    private final AccountFailureTransactions transactions;

    /** 每次失败保留事件，已锁或待锁不再累加。 */
    public void record(AccountSecurityEvent event) {
        var id = event.getUserId();
        var type = event.getUserType();
        if (id == null || type == null) {
            events.publishEvent(event);
            return;
        }
        LockoutPolicy policy = policies.getLockoutPolicy(type);
        transactions.record(event, () -> {
            locks.lockForUpdate(id, type);
            var state = locks.findByUser(id, type).orElse(null);
            boolean threshold = false;
            if (state == null || (!state.isLocked() && state.getPendingAutoLockId() == null)) {
                if (policy.enabled() && state != null && state.getLastFailedAt() != null
                        && !state.getLastFailedAt().plusMinutes(policy.attemptWindowMinutes())
                        .isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
                    locks.resetFailCount(id, type);
                }
                int attempts = locks.incrementFailCount(id, type);
                threshold = policy.enabled() && attempts >= policy.maxAttempts();
            }
            events.publishEvent(event);
            return threshold;
        }, () -> locker.lockAutomatically(id, type, LockReason.LOGIN_FAIL_EXCEED,
                policy.lockDurationMinutes() == 0 ? null : policy.lockDurationMinutes()));
    }

    /** 成功请求在线性化点重验状态，禁止清空并发登记的待锁或正式锁。 */
    @Transactional(rollbackFor = Exception.class)
    public void reset(Long id, UserTypeEnum type) {
        locks.lockForUpdate(id, type);
        if (locks.findByUser(id, type).map(LockState::requireSettled).orElse(false)) {
            throw new DataAccessResourceFailureException("Account lock changed");
        }
        locks.resetFailCount(id, type);
    }
}
