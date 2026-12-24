-- 先停止写入。非空时由临时表约束拒绝，即使客户端忽略错误也不删除数据。
CREATE TEMPORARY TABLE verify_empty_fw_audit_outbox (
    has_data BOOLEAN NOT NULL,
    CONSTRAINT ck_empty_fw_audit_outbox CHECK (has_data = FALSE)
);
SET @has_data = EXISTS (SELECT 1 FROM fw_audit_outbox LIMIT 1);
INSERT INTO verify_empty_fw_audit_outbox VALUES (@has_data);
SET @ddl = IF(@has_data = FALSE, 'DROP TABLE fw_audit_outbox', 'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
DROP TEMPORARY TABLE verify_empty_fw_audit_outbox;
