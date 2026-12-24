-- ingot-audit
SET time_zone = '+00:00';

-- IAM、File 共享待发表。新装随库生成，存量库各执行一次。无外键，不依赖中心库。
CREATE TABLE IF NOT EXISTS fw_audit_outbox (
    event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY COMMENT '来源事件唯一编号',
    payload MEDIUMTEXT NOT NULL COMMENT '待发送的审计事件',
    created_at BIGINT NOT NULL COMMENT '入队时间，UTC 毫秒',
    retry_at BIGINT NOT NULL COMMENT '下次投递时间，UTC 毫秒',
    attempts INT NOT NULL DEFAULT 0 COMMENT '重试次数',
    KEY idx_audit_due (retry_at, created_at, event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='集中审计待投递事件';
