package com.ingot.framework.security.credential.policy;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import com.ingot.framework.security.credential.service.PasswordWindow;
import java.util.Set;

import com.ingot.framework.security.credential.model.*;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 密码过期策略
 * <p>适用场景：登录</p>
 *
 * @author jymot
 * @since 2026-01-24
 */
@Data
@EqualsAndHashCode(callSuper = false)
public class PasswordExpirationPolicy implements PasswordPolicy {

    /**
     * 是否启用
     */
    private boolean enabled = true;

    /**
     * 密码最大有效天数（0表示永不过期）
     */
    private int maxDays = 90;

    /**
     * 提前N天开始提醒
     */
    private int warningDaysBefore = 7;

    /**
     * 宽限期登录次数（过期后还可以登录的次数）
     */
    private int graceLoginCount = 3;

    /**
     * 优先级（可覆盖）
     */
    private int priority = 20;

    /**
     * metadata key：宽限期剩余登录次数（Integer）
     */
    public static final String META_GRACE_REMAINING = "graceRemaining";
    /**
     * metadata key：距密码过期剩余天数（Long）
     */
    public static final String META_DAYS_LEFT = "daysLeft";

    @Override
    public CredentialPolicyType getType() {
        return CredentialPolicyType.EXPIRATION;
    }

    @Override
    public int getPriority() {
        return priority; // 使用可配置的优先级
    }

    @Override
    public boolean isBlocking() {
        return false; // 不是阻断式策略，允许宽限期登录
    }

    @Override
    public Set<CredentialScene> getApplicableScenes() {
        // 只适用于登录场景
        return Set.of(CredentialScene.LOGIN);
    }

    /** 同一 UTC 截止点用于准入和成功扣减，等号已过期。 */
    public boolean expiredAt(LocalDateTime changedAt, LocalDateTime now) {
        return enabled && maxDays > 0 && changedAt != null && decision(changedAt, now).expired();
    }

    private PasswordWindow.Decision decision(LocalDateTime changedAt, LocalDateTime now) {
        return new PasswordWindow(0, maxDays, warningDaysBefore, graceLoginCount)
                .at(changedAt.toInstant(ZoneOffset.UTC), false, now.toInstant(ZoneOffset.UTC));
    }

    @Override
    public PasswordCheckResult check(PolicyCheckContext context) {
        if (!enabled || maxDays <= 0) {
            return PasswordCheckResult.pass();
        }

        // 获取密码修改时间
        LocalDateTime lastChangedAt = context.getLastPasswordChangedAt();
        if (lastChangedAt == null) {
            // 没有记录，假设刚设置
            return PasswordCheckResult.pass();
        }

        var decision = decision(lastChangedAt, LocalDateTime.now(ZoneOffset.UTC));
        if (decision.expired()) {
            // 已过期
            Integer graceRemaining = context.getGraceLoginRemaining();
            if (graceRemaining != null && graceRemaining > 0) {
                // 还有宽限期登录次数
                return PasswordCheckResult.warning(
                        String.format("密码已过期，剩余%d次宽限登录机会", graceRemaining),
                        CredentialErrorCode.EXPIRED_WITH_GRACE
                ).addMetadata(META_GRACE_REMAINING, graceRemaining);
            } else {
                // 宽限期已用完
                return PasswordCheckResult.fail(
                        "密码已过期，请立即修改密码",
                        CredentialErrorCode.EXPIRED
                );
            }
        }

        // 检查是否需要提醒
        if (decision.warning()) {
            long daysLeft = decision.daysLeft();
            return PasswordCheckResult.warning(
                    String.format("密码将在%d天后过期，请及时修改", daysLeft),
                    CredentialErrorCode.EXPIRING_SOON
            ).addMetadata(META_DAYS_LEFT, daysLeft);
        }

        return PasswordCheckResult.pass();
    }
}
