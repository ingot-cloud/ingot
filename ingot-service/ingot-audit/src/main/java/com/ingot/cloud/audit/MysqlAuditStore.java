package com.ingot.cloud.audit;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.audit.AuditDocument;
import com.ingot.framework.audit.AuditSearch;
import com.ingot.framework.audit.AuditSource;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * <p>MySQL 存储。键集查询只返回在线记录，原地归档保留去重键及原始事件时间。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Repository
@RequiredArgsConstructor
class MysqlAuditStore implements AuditStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate db;

    // IAM 的原游标按数值排序，补齐到无符号 BIGINT 的最大位数。
    private static String key(AuditSource source, String id) {
        if (source == AuditSource.FILE) return id;
        if (!id.matches("[0-9]{1,20}")) throw new IllegalArgumentException("审计标识无效");
        return "0".repeat(20 - id.length()) + id;
    }

    @Override
    @Transactional
    public void append(AuditSource source, List<AuditDocument> events) {
        for (var event : events) {
            String id = key(source, event.id());
            try {
                db.update("""
                        INSERT INTO audit_event(source,event_id,domain_code,tenant_id,actor_id,target_type,target_id,
                            action_code,trace_id,occurred_at,category,payload)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                        """, source.name(), id, event.domain(), event.tenant(), event.actor(), event.targetType(),
                        event.targetId(), event.action(), event.trace(), event.micros(), AuditExpiry.category(source, event),
                        JSON.writeValueAsString(event));
            } catch (DuplicateKeyException duplicate) {
                String saved = db.queryForObject("SELECT payload FROM audit_event WHERE source=? AND event_id=? FOR UPDATE",
                        String.class, source.name(), id);
                if (!event.equals(decode(saved))) throw new IllegalStateException("重复审计主键对应不同事件");
            } catch (JsonProcessingException ex) {
                throw new IllegalArgumentException("事件格式无效");
            }
        }
    }

    private static AuditDocument decode(String json) {
        try {
            return JSON.readValue(json, AuditDocument.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("无法读取审计事件");
        }
    }

    @Override
    public List<AuditDocument> search(AuditSource source, AuditSearch q) {
        StringBuilder sql = new StringBuilder("SELECT payload FROM audit_event WHERE archived_at IS NULL AND source=? AND domain_code=?");
        var args = new ArrayList<Object>();
        args.add(source.name());
        args.add(q.domain());
        if (source == AuditSource.FILE) {
            var range = q.fileRange();
            if (!"PLATFORM".equals(q.domain()) || range == null) return List.of();
            if (range.tenants().isEmpty()) {
                if (!range.platform()) return List.of();
                sql.append(" AND tenant_id IS NULL");
            } else {
                sql.append(range.platform() ? " AND (tenant_id IS NULL OR tenant_id IN (" : " AND (tenant_id IN (");
                sql.append(String.join(",", java.util.Collections.nCopies(range.tenants().size(), "?"))).append("))");
                args.addAll(range.tenants());
            }
        } else if (q.tenant() == null) {
            sql.append(" AND tenant_id IS NULL");
        } else {
            filter(sql, args, "tenant_id=?", q.tenant());
        }
        filter(sql, args, "actor_id=?", q.actor());
        filter(sql, args, "target_type=?", q.targetType());
        filter(sql, args, "target_id=?", q.targetId());
        filter(sql, args, "action_code=?", q.action());
        filter(sql, args, "trace_id=?", q.trace());
        filter(sql, args, "occurred_at>=?", q.from());
        filter(sql, args, "occurred_at<?", q.until());
        if (q.cursorTime() != null) {
            sql.append(" AND (occurred_at<? OR (occurred_at=? AND event_id<?))");
            args.add(q.cursorTime());
            args.add(q.cursorTime());
            args.add(key(source, q.cursorId()));
        }
        sql.append(" ORDER BY occurred_at DESC,event_id DESC LIMIT ?");
        args.add(q.limit());
        return db.query(sql.toString(), (rs, n) -> decode(rs.getString(1)), args.toArray());
    }

    private static void filter(StringBuilder sql, List<Object> args, String expression, Object value) {
        if (value == null) return;
        sql.append(" AND ").append(expression);
        args.add(value);
    }

    @Override
    public void maintain(AuditSource source, String category, int onlineDays, int archiveDays, long now) {
        if (archiveDays > 0) {
            db.update("""
                    DELETE FROM audit_event WHERE source=? AND category=? AND archived_at<=?
                    LIMIT 1000
                    """, source.name(), category, now - Duration.ofDays(archiveDays).toMillis());
        }
        if (onlineDays > 0) {
            db.update("""
                    UPDATE audit_event SET archived_at=? WHERE source=? AND category=? AND archived_at IS NULL
                    AND occurred_at<=? LIMIT 1000
                    """, now, source.name(), category, Math.multiplyExact(now - Duration.ofDays(onlineDays).toMillis(), 1000L));
        }
    }
}
