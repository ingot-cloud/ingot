package com.ingot.cloud.file;

import com.ingot.framework.audit.AuditRetention;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * <p>文件操作审计的在线期与独立归档期。0 表示该阶段永久保留，缺少配置时不执行任务。</p>
 *
 * @param enabled 是否启用归档和清理
 * @param readDays 预览与下载授权在线保留天数
 * @param operationDays 普通操作与分享在线保留天数
 * @param criticalDays 关键操作与未分类事件在线保留天数
 * @param archiveDays 从实际归档时间起算的保留天数
 * @author jy
 * @since 1.0.0
 */
@ConfigurationProperties("ingot.file.audit-retention")
record FileAuditRetention(boolean enabled, @DefaultValue("90") int readDays,
                          @DefaultValue("180") int operationDays, @DefaultValue("365") int criticalDays,
                          @DefaultValue("180") int archiveDays) implements AuditRetention {
    FileAuditRetention {
        AuditRetention.validate(readDays, operationDays, criticalDays, archiveDays);
    }

    /** 在线日志是否需要按期限归档。 */
    @Override
    public boolean hasOnlineExpiry() {
        return readDays > 0 || operationDays > 0 || criticalDays > 0;
    }
}
