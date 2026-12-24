-- IAM 041 之后执行。先停止归档任务。回退前须确认没有租户归档，约束检查失败时原表保持不变。

SET @ddl = IF(EXISTS (SELECT 1 FROM information_schema.table_constraints WHERE table_schema = DATABASE() AND table_name = 'iam_authorization_audit_archive' AND constraint_name = 'ck_iam_archive_platform'),
    'ALTER TABLE iam_authorization_audit_archive DROP CHECK ck_iam_archive_platform, ADD CONSTRAINT ck_iam_archive_context CHECK ((domain = _ascii''PLATFORM'' AND tenant_id IS NULL) OR (domain = _ascii''TENANT'' AND tenant_id IS NOT NULL)), COMMENT = ''IAM 操作审计归档''', 'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF(NOT EXISTS (SELECT 1 FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'iam_authorization_audit' AND index_name = 'idx_iam_audit_domain_time'),
    'ALTER TABLE iam_authorization_audit ADD INDEX idx_iam_audit_domain_time (domain, occurred_at, id)', 'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF(NOT EXISTS (SELECT 1 FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'iam_authorization_audit_archive' AND index_name = 'idx_iam_archive_domain_time'),
    'ALTER TABLE iam_authorization_audit_archive ADD INDEX idx_iam_archive_domain_time (domain, archived_at, id)', 'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
