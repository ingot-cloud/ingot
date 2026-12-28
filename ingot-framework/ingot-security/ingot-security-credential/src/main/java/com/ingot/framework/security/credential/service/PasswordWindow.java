package com.ingot.framework.security.credential.service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import com.ingot.framework.commons.model.security.CredentialGrace;
import com.ingot.framework.security.credential.policy.PasswordExpirationPolicy;
import com.ingot.framework.security.credential.policy.PasswordPolicy;

/**
 * <p>一次请求使用同一策略快照。初始期限绝不因普通宽限而延长。</p>
 * @author jy
 * @since 1.0.0
 */
public record PasswordWindow(int validHours, int maxDays, int warningDays, int limit) {
    public PasswordWindow {
        if (limit < 0 || limit > 32 || warningDays < 0) throw new IllegalStateException("Invalid expiry policy");
    }

    public static PasswordWindow of(int hours, List<PasswordPolicy> policies) {
        for (var policy : policies) {
            if (policy instanceof PasswordExpirationPolicy p && p.isEnabled()) {
                return new PasswordWindow(hours, p.getMaxDays(), p.getWarningDaysBefore(), p.getGraceLoginCount());
            }
        }
        return new PasswordWindow(hours, 0, 0, 0);
    }

    /** 生效配置变化要求重新认证。 */
    public String version() {
        return CredentialGrace.hash("v1|" + validHours + "|" + maxDays + "|" + warningDays + "|" + limit);
    }

    public record Decision(boolean initialExpired, boolean expired, boolean warning, long daysLeft, Instant cutoff) {}

    public Decision at(Instant changed, boolean force, Instant now) {
        if (changed == null) throw new IllegalStateException("Missing password change time");
        Instant initial = force && validHours > 0 ? changed.plus(validHours, ChronoUnit.HOURS) : null;
        Instant ordinary = maxDays > 0 ? changed.plus(maxDays, ChronoUnit.DAYS) : null;
        boolean expired = ordinary != null && !now.isBefore(ordinary);
        boolean warning = ordinary != null && !expired && !now.isBefore(ordinary.minus(warningDays, ChronoUnit.DAYS));
        Instant cutoff = initial;
        if (!expired && ordinary != null && (initial == null || ordinary.isBefore(initial))) cutoff = ordinary;
        return new Decision(initial != null && !now.isBefore(initial), expired, warning,
                ordinary == null ? -1 : Math.max(0, ChronoUnit.DAYS.between(now, ordinary)), cutoff);
    }
}
