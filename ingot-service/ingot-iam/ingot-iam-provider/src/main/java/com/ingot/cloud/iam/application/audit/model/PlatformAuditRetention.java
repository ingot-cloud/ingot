package com.ingot.cloud.iam.application.audit.model;

import com.ingot.framework.audit.AuditRetention;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * <p>平台操作审计独立保留配置。缺少配置时不执行任务。</p>
 *
 * @param enabled 是否启用归档和清理
 * @param onlineDays 在线天数，默认 0 永久保留
 * @param archiveDays 归档后的保留天数，0 永久保留
 * @author jy
 * @since 1.0.0
 */
@ConfigurationProperties("ingot.iam.audit-retention")
public record PlatformAuditRetention(boolean enabled, @DefaultValue("0") int onlineDays,
                                     @DefaultValue("180") int archiveDays) implements AuditRetention {
    /** 在配置绑定时拒绝负数保留期限。 */
    public PlatformAuditRetention {
        AuditRetention.validate(onlineDays, archiveDays);
    }

    /** 在线日志是否需要按期限归档。 */
    @Override
    public boolean hasOnlineExpiry() {
        return onlineDays > 0;
    }
}
