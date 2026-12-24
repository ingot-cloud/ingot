package com.ingot.cloud.file;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.ingot.framework.audit.AuditMaintenance;
import com.ingot.framework.audit.AuditMode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * <p>文件操作日志按发生时间归档。每批在同一事务内锁定主记录、复制明细并删除在线数据。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@EnableConfigurationProperties(FileAuditRetention.class)
@ConditionalOnProperty(name = {"ingot.file.enabled", "ingot.file.business.enabled"}, havingValue = "true")
class FileAuditMaintenance extends AuditMaintenance<String> {
    private static final List<String> READ = List.of("PREVIEW", "DOWNLOAD");
    private static final List<String> OPERATIONS = List.of("UPLOAD", "ENABLE", "DISABLE", "CONFIGURE",
            "DELETE", "TRASH", "AUTO_TRASH", "RESTORE", "PUBLISH", "UNPUBLISH",
            "SHARE_CREATE", "SHARE_REVOKE", "SHARE_DOWNLOAD");

    private final FileData data;
    private final FileAuditRetention retention;
    private final NamedParameterJdbcTemplate jdbc;

    FileAuditMaintenance(FileData data, FileAuditRetention retention) {
        this.data = data;
        this.retention = retention;
        this.jdbc = new NamedParameterJdbcTemplate(data.db);
    }

    /** 未分类的新操作按关键变更保留。归档到期仅从归档时间计算。 */
    @Scheduled(cron = "0 15 * * * *", zone = "UTC")
    void maintain() {
        if (data.audit.mode() == AuditMode.LOCAL) runBatches(retention, data.fileClock, data.tx);
    }

    @Override
    protected List<String> lockExpired(Instant cutoff, int limit) {
        return data.db.queryForList("""
                SELECT audit_id FROM file_audit_archive WHERE archived_at<=?
                ORDER BY archived_at,audit_id LIMIT ? FOR UPDATE SKIP LOCKED
                """, String.class, cutoff.toEpochMilli(), limit);
    }

    @Override
    protected int purge(List<String> ids) {
        return jdbc.update("DELETE FROM file_audit_archive WHERE audit_id IN (:ids)", Map.of("ids", ids));
    }

    @Override
    protected List<String> lockOnline(Instant now, int limit) {
        var params = Map.of("reads", READ, "operations", OPERATIONS, "limit", limit,
                "readAt", cutoffMillis(now, retention.readDays()), "operationAt", cutoffMillis(now, retention.operationDays()),
                "criticalAt", cutoffMillis(now, retention.criticalDays()));
        return jdbc.queryForList("""
                SELECT audit_id FROM file_audit
                WHERE (occurred_at<=:readAt AND action_code IN (:reads))
                   OR (occurred_at<=:operationAt AND action_code IN (:operations))
                   OR (occurred_at<=:criticalAt AND action_code NOT IN (:reads) AND action_code NOT IN (:operations))
                ORDER BY occurred_at,audit_id LIMIT :limit FOR UPDATE SKIP LOCKED
                """, params, String.class);
    }

    private static long cutoffMillis(Instant now, int days) {
        return days == 0 ? Long.MIN_VALUE : cutoff(now, days).toEpochMilli();
    }

    @Override
    protected int archive(List<String> ids, Instant archivedAt) {
        return jdbc.update("""
                INSERT INTO file_audit_archive
                    (audit_id,occurred_at,request_id,actor_id,file_id,action_code,outcome,reason_text,
                     storage_id,tenant_id,policy_id,changes_json,archived_at)
                SELECT a.audit_id,a.occurred_at,a.request_id,a.actor_id,a.file_id,a.action_code,a.outcome,
                       a.reason_text,s.storage_id,s.tenant_id,p.policy_id,p.changes_json,:now
                  FROM file_audit a LEFT JOIN file_storage_audit s ON s.audit_id=a.audit_id
                  LEFT JOIN file_policy_audit p ON p.audit_id=a.audit_id WHERE a.audit_id IN (:ids)
                """, Map.of("ids", ids, "now", archivedAt.toEpochMilli()));
    }

    @Override
    protected int removeOnline(List<String> ids) {
        var selected = Map.of("ids", ids);
        jdbc.update("DELETE FROM file_storage_audit WHERE audit_id IN (:ids)", selected);
        jdbc.update("DELETE FROM file_policy_audit WHERE audit_id IN (:ids)", selected);
        return jdbc.update("DELETE FROM file_audit WHERE audit_id IN (:ids)", selected);
    }
}
