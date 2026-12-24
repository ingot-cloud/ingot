package com.ingot.cloud.audit;

import java.util.List;

import com.ingot.framework.audit.AuditDocument;
import com.ingot.framework.audit.AuditRetention;
import com.ingot.framework.audit.AuditSource;
import com.ingot.framework.audit.IamAuditPolicies;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * <p>按来源复用既有期限，租户 IAM 记录不参与平台归档。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@ConditionalOnProperty(name = "ingot.audit.mode", havingValue = "CENTRAL")
class AuditExpiry {
    private final AuditStore store;
    private final List<Rule> rules;

    /**
     * <p>单一事件类别的两阶段保留期限。</p>
     * @author jy
     * @since 1.0.0
     */
    private record Rule(AuditSource source, String category, boolean enabled, int days, int archive) {
    }

    AuditExpiry(AuditStore store, Environment env) {
        this.store = store;
        var iam = IamAuditPolicies.from(env);
        rules = List.of(iamRule("online", iam.platform()), iamRule("tenant", iam.tenant()),
                fileRule(env, "read", 90), fileRule(env, "operation", 180), fileRule(env, "critical", 365));
    }

    private static Rule iamRule(String category, IamAuditPolicies.Policy policy) {
        return new Rule(AuditSource.IAM, category, policy.enabled(), policy.onlineDays(), policy.archiveDays());
    }

    private static Rule fileRule(Environment env, String category, int fallback) {
        String prefix = "ingot.file.audit-retention.";
        int days = env.getProperty(prefix + category + "-days", Integer.class, fallback);
        int archive = env.getProperty(prefix + "archive-days", Integer.class, 180);
        AuditRetention.validate(days, archive);
        return new Rule(AuditSource.FILE, category, env.getProperty(prefix + "enabled", Boolean.class, false), days, archive);
    }

    static String category(AuditSource source, AuditDocument event) {
        if (source == AuditSource.IAM) return "PLATFORM".equals(event.domain()) ? "online" : "tenant";
        return switch (event.action()) {
            case "PREVIEW", "DOWNLOAD" -> "read";
            case "UPLOAD", "ENABLE", "DISABLE", "CONFIGURE", "DELETE", "TRASH", "AUTO_TRASH", "RESTORE",
                    "PUBLISH", "UNPUBLISH", "SHARE_CREATE", "SHARE_REVOKE", "SHARE_DOWNLOAD" -> "operation";
            default -> "critical";
        };
    }

    @Scheduled(fixedDelay = 60000)
    void maintain() {
        long now = System.currentTimeMillis();
        for (var rule : rules) {
            if (rule.enabled()) store.maintain(rule.source(), rule.category(), rule.days(), rule.archive(), now);
        }
    }
}
