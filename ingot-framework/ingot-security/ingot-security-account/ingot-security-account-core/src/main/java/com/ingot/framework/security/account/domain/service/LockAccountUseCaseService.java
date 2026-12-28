package com.ingot.framework.security.account.domain.service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import com.ingot.framework.commons.model.security.SessionRevokeReason;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.account.domain.model.AccountLockSignal;
import com.ingot.framework.security.account.domain.model.AccountSecurityEvent;
import com.ingot.framework.security.account.domain.model.LockState;
import com.ingot.framework.security.account.domain.model.enums.EventSource;
import com.ingot.framework.security.account.domain.model.enums.LockReason;
import com.ingot.framework.security.account.domain.model.enums.LockType;
import com.ingot.framework.security.account.domain.port.inbound.LockAccountUseCase;
import com.ingot.framework.security.account.domain.port.outbound.AccountLockSignalPort;
import com.ingot.framework.security.account.domain.port.outbound.LockStatePort;
import com.ingot.framework.security.account.domain.port.outbound.SecurityEventPort;
import com.ingot.framework.security.account.domain.port.outbound.SessionRevocationPort;
import com.ingot.framework.security.account.domain.port.outbound.UserAccountPort;
import com.ingot.framework.security.account.domain.support.AfterCommitActions;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import com.ingot.framework.security.account.domain.port.outbound.AccountMutationPort;
import com.ingot.framework.commons.model.security.SecurityMutationType;

/**
 * 锁定账号用例实现
 *
 * @author jymot
 * @since 2026-02-13
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LockAccountUseCaseService implements LockAccountUseCase {

    private final AccountMutationPort mutations;
    private final UserAccountPort userAccountPort;
    private final LockStatePort lockStatePort;
    private final SecurityEventPort securityEventPort;
    private final AccountLockSignalPort accountLockSignalPort;
    private final SessionRevocationPort sessionRevocationPort;

    @Override
    public void lockManually(LockCommand command) {
        if (alreadyLocked(command.getUserId(), command.getUserType())) return;
        mutations.execute(command.getUserId(), command.getUserType(), SecurityMutationType.LOCK, () -> {
            doLockManually(command); return null;
        });
    }

    private void doLockManually(LockCommand command) {
        log.info("管理员 {} 手动锁定用户 {}", command.getOperatorId(), command.getUserId());

        if (alreadyLocked(command.getUserId(), command.getUserType())) {
            log.info("用户 {} 已处于锁定状态，跳过重复手动锁定", command.getUserId());
            return;
        }

        // 1. 更新锁定状态（fw_security_account_lock_state 表）
        lockStatePort.updateLockStatus(
                command.getUserId(),
                command.getUserType(),
                true,
                command.getLockedUntil(),
                command.getReason().getCode(),
                LockType.MANUAL,
                command.getOperatorId(),
                command.getOperatorName()
        );

        // 2. 同步更新用户表 locked 字段
        userAccountPort.updateLockStatus(command.getUserId(), command.getUserType(), true);

        // 3. 发布账号锁定事件
        AccountSecurityEvent event = AccountSecurityEvent.accountLocked(
                command.getUserId(),
                command.getUserType(),
                command.getReason().getCode(),
                command.getReasonDetail(),
                command.getSource(),
                command.getOperatorId(),
                command.getOperatorName()
        );
        securityEventPort.publishEvent(event);

        scheduleWriteLockSignal(command.getUserId(), command.getUserType(), command.getLockedUntil());
        scheduleRevokeSessions(command.getUserId(), command.getOperatorId());

        log.info("用户 {} 已被锁定", command.getUserId());
    }

    @Override
    public void lockAutomatically(Long userId, UserTypeEnum userType,
                                   LockReason reason, Integer durationMinutes) {
        lockAutomatically(userId, userType, reason, durationMinutes, null);
    }

    @Override
    public void lockAutomatically(Long userId, UserTypeEnum userType, LockReason reason,
                                  Integer durationMinutes, Long tenantId) {
        if (alreadyLocked(userId, userType)) return;
        mutations.execute(userId, userType, SecurityMutationType.LOCK, () -> {
            doLockAutomatically(userId, userType, reason, durationMinutes, tenantId); return null;
        });
    }

    private void doLockAutomatically(Long userId, UserTypeEnum userType, LockReason reason,
                                     Integer durationMinutes, Long tenantId) {
        log.warn("系统自动锁定用户 {}，原因: {}", userId, reason.getDescription());

        if (alreadyLocked(userId, userType)) {
            log.info("用户 {} 已处于锁定状态，跳过重复自动锁定", userId);
            return;
        }

        // 计算锁定到期时间
        LocalDateTime lockedUntil = null;
        if (durationMinutes != null && durationMinutes > 0) {
            lockedUntil = LocalDateTime.now(ZoneOffset.UTC).plusMinutes(durationMinutes);
        }

        // 1. 更新锁定状态
        lockStatePort.updateLockStatus(
                userId,
                userType,
                true,
                lockedUntil,
                reason.getCode(),
                LockType.AUTO,
                null,
                null
        );

        // 2. 同步更新用户表 locked 字段
        userAccountPort.updateLockStatus(userId, userType, true);

        // 3. 发布账号锁定事件
        AccountSecurityEvent event = AccountSecurityEvent.accountLocked(
                userId,
                userType,
                reason.getCode(),
                reason.getDescription(),
                EventSource.SYSTEM,
                null,
                null
        );
        event.setTenantId(tenantId);
        securityEventPort.publishEvent(event);

        scheduleWriteLockSignal(userId, userType, lockedUntil);
        scheduleRevokeSessions(userId, null);

        log.info("用户 {} 已被自动锁定，到期时间: {}", userId, lockedUntil);
    }

    /**
     * 锁定状态只拦截新的认证请求，已签发的会话必须显式撤销才会真正断开。
     */
    private void scheduleRevokeSessions(Long userId, Long actorId) {
        AfterCommitActions.run(() -> sessionRevocationPort.revokeUserSessions(
                userId, SessionRevokeReason.ACCOUNT_LOCKED, actorId));
    }

    private void scheduleWriteLockSignal(Long userId, UserTypeEnum userType, LocalDateTime lockedUntil) {
        String username = userAccountPort.findById(userId, userType)
                .map(account -> account.getUsername())
                .orElse(null);
        AccountLockSignal signal = new AccountLockSignal(userId, userType, username, lockedUntil);
        AfterCommitActions.run(() -> accountLockSignalPort.writeLocked(signal));
    }

    private boolean alreadyLocked(Long userId, UserTypeEnum userType) {
        return lockStatePort.findByUser(userId, userType)
                .map(LockState::requireSettled)
                .orElse(false);
    }
}
