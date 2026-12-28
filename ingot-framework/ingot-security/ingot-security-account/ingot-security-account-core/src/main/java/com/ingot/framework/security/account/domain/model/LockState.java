package com.ingot.framework.security.account.domain.model;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.account.domain.model.enums.LockType;
import lombok.Builder;
import lombok.Data;

/**
 * 账号锁定状态领域模型
 *
 * @author jymot
 * @since 2026-02-13
 */
@Data
@Builder
public class LockState {
    /**
     * ID
     */
    private Long id;

    /**
     * 用户ID
     */
    private Long userId;

    /**
     * 用户类型
     */
    private UserTypeEnum userType;

    /**
     * 是否锁定
     */
    private Boolean locked;

    /** 已达阈值、等待持久阻断的变更。Member 始终为空。 */
    private String pendingAutoLockId;

    /**
     * 锁定类型
     */
    private LockType lockType;

    /**
     * 锁定原因代码
     */
    private String lockReasonCode;

    /**
     * 锁定原因详情
     */
    private String lockReasonDetail;

    /**
     * 锁定时间
     */
    private LocalDateTime lockedAt;

    /**
     * 锁定到期时间（NULL表示永久锁定）
     */
    private LocalDateTime lockedUntil;

    /**
     * 操作人ID
     */
    private Long operatorId;

    /**
     * 操作人姓名
     */
    private String operatorName;

    /**
     * 连续失败次数
     */
    private Integer failedLoginCount;

    /**
     * 最后失败时间
     */
    private LocalDateTime lastFailedAt;

    /**
     * 创建时间
     */
    private LocalDateTime createdAt;

    /**
     * 更新时间
     */
    private LocalDateTime updatedAt;

    /**
     * 检查是否已锁定
     */
    public boolean isLocked() {
        return Boolean.TRUE.equals(locked);
    }

    /** 待处理期间，任何需要确定锁定态的请求均应重试。 */
    public boolean requireSettled() {
        if (pendingAutoLockId != null) {
            throw new org.springframework.dao.DataAccessResourceFailureException("Account lock pending");
        }
        return isLocked();
    }

    /**
     * 检查是否为临时锁定（有到期时间）
     */
    public boolean isTemporaryLock() {
        return isLocked() && lockedUntil != null;
    }

    /**
     * 检查是否为永久锁定
     */
    public boolean isPermanentLock() {
        return isLocked() && lockedUntil == null;
    }

    /**
     * 检查锁定是否已过期
     */
    public boolean isLockExpired() {
        if (!isLocked() || lockedUntil == null) {
            return false;
        }
        return !LocalDateTime.now(ZoneOffset.UTC).isBefore(lockedUntil);
    }
}
