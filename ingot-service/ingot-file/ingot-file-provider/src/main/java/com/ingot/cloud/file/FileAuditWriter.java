package com.ingot.cloud.file;

import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.cloud.file.api.FileManagement;
import com.ingot.framework.audit.AuditChanges;
import com.ingot.framework.audit.AuditMode;
import com.ingot.framework.audit.AuditDocument;
import com.ingot.framework.audit.AuditEvent;
import com.ingot.framework.audit.AuditRecorder;
import com.ingot.framework.audit.InAudit;

/**
 * <p>文件、策略与存储的审计适配器。主记录或待发快照复用调用方的连接和事务。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@InAudit(source = "file", fields = {"version", "name", "access", "allowShare", "allowedTypes", "maxBytes",
        "sizes", "uploadTtlSeconds", "multipartTtlSeconds", "shareMaxSeconds", "retentionDays", "orphanDays", "trashDays"})
final class FileAuditWriter {
    static final String UPDATE_POLICY = "UPDATE_POLICY";
    static final String STORAGE_PREFIX = "STORAGE_";
    private static final AuditRecorder AUDIT = AuditRecorder.forType(FileAuditWriter.class);

    private FileAuditWriter() {
    }

    static void file(FileData data, String request, String actor, String file, String action, String result, String reason) {
        if (data.audit.mode() == AuditMode.OFF) return;
        var event = event(data, request, actor, action, result, reason).targetType(FileManagement.OBJECT).targetId(file);
        if (data.audit.mode() == AuditMode.CENTRAL) {
            event.tenantId(data.db.queryForObject("SELECT tenant_id FROM file_catalog WHERE file_id=?", String.class, file));
        }
        AUDIT.record(event, AuditChanges.EMPTY, entry -> append(data, entry));
    }

    static void storage(FileData data, String request, String actor, String storage, String tenant,
                        String action, String result, String reason) {
        if (data.audit.mode() == AuditMode.OFF) return;
        var event = event(data, request, actor, action, result, reason)
                .targetType(FileManagement.STORAGE).targetId(storage).tenantId(tenant);
        AUDIT.record(event, AuditChanges.EMPTY, entry -> append(data, entry));
    }

    static void policy(FileData data, String request, String actor, String policy, String reason,
                       ObjectNode before, ObjectNode after) {
        if (data.audit.mode() == AuditMode.OFF) return;
        var event = event(data, request, actor, UPDATE_POLICY, AuditEvent.COMMITTED, reason)
                .targetType(FileManagement.POLICY).targetId(policy);
        AUDIT.record(event, AUDIT.diff(before, after), entry -> append(data, entry));
    }

    /** 历史差异也按当前声明裁剪，只在通过策略读取授权后调用。 */
    static ObjectNode readChanges(FileData data, String json) {
        var stored = data.decode(json, ObjectNode.class);
        var result = data.json.createObjectNode();
        for (String side : new String[]{"before", "after"}) {
            if (stored.get(side) instanceof ObjectNode fields) result.set(side, AUDIT.project(fields));
        }
        return result;
    }

    private static AuditEvent.AuditEventBuilder event(FileData data, String request, String actor, String action,
                                                      String result, String reason) {
        return AuditEvent.builder().id(UUID.randomUUID().toString()).actorId(actor).traceId(request)
                .action(action).result(result).reason(reason).occurredAt(Instant.ofEpochMilli(data.fileClock.millis()));
    }

    private static int append(FileData data, AuditEvent event) {
        if (data.audit.mode() == AuditMode.CENTRAL) {
            var detail = new java.util.LinkedHashMap<String, String>();
            if (event.reason() != null) detail.put("reason", event.reason());
            if (FileManagement.POLICY.equals(event.targetType())) detail.put("changes", data.encode(event.changes()));
            return data.audit.enqueue(AuditDocument.of(event, "PLATFORM", detail));
        }
        // 策略和存储操作用独立扩展表标识对象，避免误入按文件关联的租户查询。
        boolean file = FileManagement.OBJECT.equals(event.targetType());
        int inserted = data.db.update("""
                INSERT INTO file_audit (audit_id,occurred_at,request_id,actor_id,file_id,action_code,outcome,reason_text)
                VALUES (?,?,?,?,?,?,?,?)
                """, event.id(), event.occurredAt().toEpochMilli(), event.traceId(), event.actorId(), file ? event.targetId() : null,
                event.action(), event.result(), event.reason());
        if (inserted != 1 || file) return inserted;
        int details = switch (event.targetType()) {
            case FileManagement.STORAGE -> data.db.update("""
                    INSERT INTO file_storage_audit (audit_id,storage_id,tenant_id) VALUES (?,?,?)
                    """, event.id(), event.targetId(), event.tenantId());
            case FileManagement.POLICY -> data.db.update("""
                    INSERT INTO file_policy_audit (audit_id,policy_id,changes_json) VALUES (?,?,?)
                    """, event.id(), event.targetId(), data.encode(event.changes()));
            default -> throw new IllegalArgumentException("文件审计对象类型无效");
        };
        if (details != 1) throw new IllegalStateException("文件审计扩展写入数量异常");
        return inserted;
    }
}
