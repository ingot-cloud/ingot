package com.ingot.framework.audit;

import org.springframework.core.env.Environment;

/**
 * <p>IAM 来源和集中服务共享同一组分域期限。未显式启用的域不移动或清理数据。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public record IamAuditPolicies(Policy platform, Policy tenant) {
    /** 读取公共配置，保留既有平台配置路径。 */
    public static IamAuditPolicies from(Environment env) {
        return new IamAuditPolicies(read(env, "ingot.iam.audit-retention.", 0),
                read(env, "ingot.iam.tenant-audit-retention.", 180));
    }

    private static Policy read(Environment env, String prefix, int onlineDays) {
        return new Policy(env.getProperty(prefix + "enabled", Boolean.class, false),
                env.getProperty(prefix + "online-days", Integer.class, onlineDays),
                env.getProperty(prefix + "archive-days", Integer.class, 180));
    }

    /**
     * <p>单个域的保留期限。0 表示对应阶段永久保留。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    public record Policy(boolean enabled, int onlineDays, int archiveDays) implements AuditRetention {
        /** 负数期限会导致启动失败。 */
        public Policy {
            AuditRetention.validate(onlineDays, archiveDays);
        }

        @Override
        public boolean hasOnlineExpiry() {
            return onlineDays > 0;
        }
    }
}
