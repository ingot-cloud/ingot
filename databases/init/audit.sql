-- 独立 ingot_audit 库。已归档事件移出在线查询范围，保留唯一键直至清理。
CREATE TABLE IF NOT EXISTS audit_event (
    source VARCHAR(8) NOT NULL, event_id VARCHAR(64) NOT NULL,
    domain_code VARCHAR(12) NOT NULL, tenant_id VARCHAR(64),
    actor_id VARCHAR(128) NOT NULL, target_type VARCHAR(128) NOT NULL,
    target_id VARCHAR(128), action_code VARCHAR(64) NOT NULL, trace_id VARCHAR(128),
    occurred_at BIGINT NOT NULL, category VARCHAR(16) NOT NULL, archived_at BIGINT,
    payload MEDIUMTEXT NOT NULL,
    PRIMARY KEY (source,event_id),
    INDEX audit_source(source,domain_code,archived_at,occurred_at,event_id),
    INDEX audit_page(source,domain_code,tenant_id,archived_at,occurred_at,event_id),
    INDEX audit_target(source,domain_code,archived_at,target_type,target_id,occurred_at,event_id),
    INDEX audit_actor(source,domain_code,tenant_id,archived_at,actor_id,occurred_at,event_id),
    INDEX audit_trace(source,trace_id),
    INDEX audit_age(source,category,archived_at,occurred_at,event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
