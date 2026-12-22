package com.ingot.cloud.iam.application.audit.model;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 平台操作审计独立保留配置。缺少配置时不执行任务。
 *
 * @param enabled 是否启用归档和清理
 * @param onlineDays 在线天数，默认 0 永久保留
 * @param archiveDays 归档后的保留天数，0 永久保留
 * @author jy
 * @since 1.0.0
 */
@ConfigurationProperties("ingot.iam.audit-retention")
public record PlatformAuditRetention(boolean enabled, @DefaultValue("0") int onlineDays,
                                     @DefaultValue("180") int archiveDays) {
    public PlatformAuditRetention {
        if (onlineDays < 0 || archiveDays < 0) {
            throw new IllegalArgumentException("平台审计保留天数不能为负数");
        }
    }
}
