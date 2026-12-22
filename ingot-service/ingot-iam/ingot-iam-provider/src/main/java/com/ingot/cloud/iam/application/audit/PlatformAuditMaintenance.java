package com.ingot.cloud.iam.application.audit;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import com.ingot.cloud.iam.application.audit.model.PlatformAuditRetention;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamAuthorizationAuditMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 平台操作审计归档与到期清理。租户操作和安全事件不参与此任务。
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@EnableConfigurationProperties(PlatformAuditRetention.class)
public class PlatformAuditMaintenance {
    private static final int BATCH = 200;
    private static final int MAX_BATCHES = 10;
    private final PlatformAuditRetention retention;
    private final IamAuthorizationAuditMapper audits;
    private final TransactionTemplate transactions;

    /** 按 UTC 计算边界，归档和在线删除使用同一批主键和同一事务。 */
    @Scheduled(cron = "0 25 * * * *", zone = "UTC")
    public void maintain() {
        if (!retention.enabled()) return;
        var now = LocalDateTime.now(ZoneOffset.UTC);
        if (retention.archiveDays() > 0) {
            var cutoff = now.minusDays(retention.archiveDays());
            for (int i = 0; i < MAX_BATCHES; i++) {
                if (transactions.execute(tx -> {
                    var ids = audits.lockExpiredPlatformArchive(cutoff, BATCH);
                    return ids.isEmpty() ? 0 : audits.purgePlatformArchive(ids);
                }) < BATCH) break;
            }
        }
        if (retention.onlineDays() == 0) return;
        var cutoff = now.minusDays(retention.onlineDays());
        for (int i = 0; i < MAX_BATCHES; i++) {
            if (transactions.execute(tx -> archive(cutoff)) < BATCH) break;
        }
    }

    private int archive(LocalDateTime cutoff) {
        var ids = audits.lockPlatformAudit(cutoff, BATCH);
        if (ids.isEmpty()) return 0;
        if (audits.archivePlatform(ids, LocalDateTime.now(ZoneOffset.UTC)) != ids.size()
                || audits.removeArchivedPlatform(ids) != ids.size()) {
            throw new IllegalStateException("平台审计归档数量不一致");
        }
        return ids.size();
    }
}
