-- 先停止写入。非空时由临时表约束拒绝，即使客户端忽略错误也不删除数据。
CREATE TEMPORARY TABLE verify_empty_audit_event (
    has_data BOOLEAN NOT NULL,
    CONSTRAINT ck_empty_audit_event CHECK (has_data = FALSE)
);
SET @has_data = EXISTS (SELECT 1 FROM audit_event LIMIT 1);
INSERT INTO verify_empty_audit_event VALUES (@has_data);
SET @ddl = IF(@has_data = FALSE, 'DROP TABLE audit_event', 'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
DROP TEMPORARY TABLE verify_empty_audit_event;
