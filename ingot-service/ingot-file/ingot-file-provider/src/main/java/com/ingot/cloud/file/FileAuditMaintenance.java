package com.ingot.cloud.file;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 文件操作日志按发生时间归档。每批在同一事务内锁定主记录、复制明细并删除在线数据。
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@EnableConfigurationProperties(FileAuditRetention.class)
@ConditionalOnProperty(name = {"ingot.file.enabled", "ingot.file.business.enabled"}, havingValue = "true")
class FileAuditMaintenance {
    private static final int BATCH = 200;
    private static final int MAX_BATCHES = 10;
    private static final List<String> READ = List.of("PREVIEW", "DOWNLOAD");
    private static final List<String> OPERATIONS = List.of("UPLOAD", "ENABLE", "DISABLE", "CONFIGURE",
            "DELETE", "TRASH", "AUTO_TRASH", "RESTORE", "PUBLISH", "UNPUBLISH",
            "SHARE_CREATE", "SHARE_REVOKE", "SHARE_DOWNLOAD");

    private final FileData data;
    private final FileAuditRetention retention;

    /** 未分类的新操作按关键变更保留。归档到期仅从归档时间计算。 */
    @Scheduled(cron = "0 15 * * * *", zone = "UTC")
    void maintain() {
        if (!retention.enabled()) return;
        long now = data.fileClock.millis();
        var jdbc = new NamedParameterJdbcTemplate(data.db);
        if (retention.archiveDays() > 0) {
            long cutoff = now - Duration.ofDays(retention.archiveDays()).toMillis();
            batches(() -> {
                var ids = data.db.queryForList("""
                        SELECT audit_id FROM file_audit_archive WHERE archived_at<=?
                        ORDER BY archived_at,audit_id LIMIT ? FOR UPDATE SKIP LOCKED
                        """, String.class, cutoff, BATCH);
                return ids.isEmpty() ? 0 : jdbc.update("DELETE FROM file_audit_archive WHERE audit_id IN (:ids)",
                        Map.of("ids", ids));
            });
        }
        if (retention.readDays() == 0 && retention.operationDays() == 0 && retention.criticalDays() == 0) return;
        var params = Map.of("reads", READ, "operations", OPERATIONS, "limit", BATCH,
                "readAt", cutoff(now, retention.readDays()), "operationAt", cutoff(now, retention.operationDays()),
                "criticalAt", cutoff(now, retention.criticalDays()));
        batches(() -> {
            List<String> ids = jdbc.queryForList("""
                    SELECT audit_id FROM file_audit
                    WHERE (occurred_at<=:readAt AND action_code IN (:reads))
                       OR (occurred_at<=:operationAt AND action_code IN (:operations))
                       OR (occurred_at<=:criticalAt AND action_code NOT IN (:reads) AND action_code NOT IN (:operations))
                    ORDER BY occurred_at,audit_id LIMIT :limit FOR UPDATE SKIP LOCKED
                    """, params, String.class);
            if (ids.isEmpty()) return 0;
            var selected = Map.of("ids", ids, "now", data.fileClock.millis());
            int copied = jdbc.update("""
                    INSERT INTO file_audit_archive
                        (audit_id,occurred_at,request_id,actor_id,file_id,action_code,outcome,reason_text,
                         storage_id,tenant_id,policy_id,changes_json,archived_at)
                    SELECT a.audit_id,a.occurred_at,a.request_id,a.actor_id,a.file_id,a.action_code,a.outcome,
                           a.reason_text,s.storage_id,s.tenant_id,p.policy_id,p.changes_json,:now
                      FROM file_audit a LEFT JOIN file_storage_audit s ON s.audit_id=a.audit_id
                      LEFT JOIN file_policy_audit p ON p.audit_id=a.audit_id WHERE a.audit_id IN (:ids)
                    """, selected);
            if (copied != ids.size()) throw new IllegalStateException("文件审计归档数量不一致");
            jdbc.update("DELETE FROM file_storage_audit WHERE audit_id IN (:ids)", selected);
            jdbc.update("DELETE FROM file_policy_audit WHERE audit_id IN (:ids)", selected);
            if (jdbc.update("DELETE FROM file_audit WHERE audit_id IN (:ids)", selected) != copied) {
                throw new IllegalStateException("文件审计在线清理数量不一致");
            }
            return copied;
        });
    }

    private static long cutoff(long now, int days) {
        return days == 0 ? Long.MIN_VALUE : now - Duration.ofDays(days).toMillis();
    }

    private void batches(IntSupplier operation) {
        for (int i = 0; i < MAX_BATCHES; i++) {
            if (data.tx.execute(status -> operation.getAsInt()) < BATCH) return;
        }
    }
}
