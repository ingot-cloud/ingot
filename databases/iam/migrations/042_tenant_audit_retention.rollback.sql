-- IAM 041 之后执行。先停止归档任务。回退前须确认没有租户归档，约束检查失败时原表保持不变。

SET @ddl = IF(EXISTS (SELECT 1 FROM information_schema.table_constraints WHERE table_schema = DATABASE() AND table_name = 'iam_authorization_audit_archive' AND constraint_name = 'ck_iam_archive_context'),
    'ALTER TABLE iam_authorization_audit_archive DROP CHECK ck_iam_archive_context, ADD CONSTRAINT ck_iam_archive_platform CHECK (domain = ''PLATFORM'' AND tenant_id IS NULL), COMMENT = ''平台操作审计归档''', 'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS (SELECT 1 FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'iam_authorization_audit' AND index_name = 'idx_iam_audit_domain_time'),
    'ALTER TABLE iam_authorization_audit DROP INDEX idx_iam_audit_domain_time', 'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS (SELECT 1 FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'iam_authorization_audit_archive' AND index_name = 'idx_iam_archive_domain_time'),
    'ALTER TABLE iam_authorization_audit_archive DROP INDEX idx_iam_archive_domain_time', 'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
