package com.ingot.cloud.iam.application.audit;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import com.ingot.cloud.iam.application.audit.model.PlatformAuditRetention;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamAuthorizationAuditMapper;
import com.ingot.framework.audit.AuditMaintenance;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * <p>平台操作审计归档与到期清理。租户操作和安全事件不参与此任务。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@EnableConfigurationProperties(PlatformAuditRetention.class)
public class PlatformAuditMaintenance extends AuditMaintenance<BigInteger> {
    private final PlatformAuditRetention retention;
    private final IamAuthorizationAuditMapper audits;
    private final TransactionTemplate transactions;

    /** 按 UTC 计算边界，归档和在线删除使用同一批主键和同一事务。 */
    @Scheduled(cron = "0 25 * * * *", zone = "UTC")
    public void maintain() {
        runBatches(retention, Clock.systemUTC(), transactions);
    }

    @Override
    protected List<BigInteger> lockOnline(Instant now, int limit) {
        return audits.lockPlatformAudit(utc(cutoff(now, retention.onlineDays())), limit);
    }

    @Override
    protected int archive(List<BigInteger> ids, Instant archivedAt) {
        return audits.archivePlatform(ids, utc(archivedAt));
    }

    @Override
    protected int removeOnline(List<BigInteger> ids) {
        return audits.removeArchivedPlatform(ids);
    }

    @Override
    protected List<BigInteger> lockExpired(Instant cutoff, int limit) {
        return audits.lockExpiredPlatformArchive(utc(cutoff), limit);
    }

    @Override
    protected int purge(List<BigInteger> ids) {
        return audits.purgePlatformArchive(ids);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
