package com.ingot.cloud.file;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 文件操作审计的在线期与独立归档期。0 表示该阶段永久保留，缺少配置时不执行任务。
 *
 * @author jy
 * @since 1.0.0
 */
@ConfigurationProperties("ingot.file.audit-retention")
record FileAuditRetention(boolean enabled, @DefaultValue("90") int readDays,
                          @DefaultValue("180") int operationDays, @DefaultValue("365") int criticalDays,
                          @DefaultValue("180") int archiveDays) {
    FileAuditRetention {
        if (readDays < 0 || operationDays < 0 || criticalDays < 0 || archiveDays < 0) {
            throw new IllegalArgumentException("文件审计保留天数不能为负数");
        }
    }
}
