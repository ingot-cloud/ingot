package com.ingot.cloud.iam.application.audit;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamAuthorizationAuditMapper;
import com.ingot.framework.audit.AuditClient;
import com.ingot.framework.audit.AuditMaintenance;
import com.ingot.framework.audit.AuditMode;
import com.ingot.framework.audit.IamAuditPolicies;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * <p>本地 IAM 归档与清理。平台与租户按各自期限分批处理，保留原租户标识。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
public class IamAuditMaintenance {
    private final IamAuditPolicies policies;
    private final IamAuthorizationAuditMapper audits;
    private final TransactionTemplate transactions;
    private final AuditClient client;

    @Bean
    static IamAuditPolicies iamAuditPolicies(Environment env) {
        return IamAuditPolicies.from(env);
    }

    /** 按 UTC 计算边界，归档和在线删除使用同一批主键和同一事务。 */
    @Scheduled(cron = "0 25 * * * *", zone = "UTC")
    public void maintain() {
        if (client.mode() != AuditMode.LOCAL) return;
        new DomainMaintenance("PLATFORM", policies.platform()).run();
        new DomainMaintenance("TENANT", policies.tenant()).run();
    }

    /** 单次批处理固定授权域，所有读写均携带相同的域条件。 */
    @RequiredArgsConstructor
    private final class DomainMaintenance extends AuditMaintenance<BigInteger> {
        private final String domain;
        private final IamAuditPolicies.Policy retention;

        void run() {
            runBatches(retention, Clock.systemUTC(), transactions);
        }

        @Override
        protected List<BigInteger> lockOnline(Instant now, int limit) {
            return audits.lockAudit(domain, utc(cutoff(now, retention.onlineDays())), limit);
        }

        @Override
        protected int archive(List<BigInteger> ids, Instant archivedAt) {
            return audits.archiveAudit(domain, ids, utc(archivedAt));
        }

        @Override
        protected int removeOnline(List<BigInteger> ids) {
            return audits.removeArchivedAudit(domain, ids);
        }

        @Override
        protected List<BigInteger> lockExpired(Instant cutoff, int limit) {
            return audits.lockExpiredArchive(domain, utc(cutoff), limit);
        }

        @Override
        protected int purge(List<BigInteger> ids) {
            return audits.purgeArchive(domain, ids);
        }
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
