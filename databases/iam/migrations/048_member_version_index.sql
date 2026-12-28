-- 仅对缺少该索引的已有 IAM 库执行。定义不一致时由同名冲突阻止覆盖。
SET @member_version_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema = DATABASE() AND table_name = 'iam_tenant_member'
       AND index_name = 'idx_iam_tenant_member_version'
     GROUP BY index_name
    HAVING GROUP_CONCAT(column_name ORDER BY seq_in_index) = 'tenant_id,version'
       AND COUNT(*) = 2 AND MIN(non_unique) = 1 AND MIN(is_visible) = 'YES'
       AND MIN(index_type) = 'BTREE' AND MIN(collation) = 'A' AND MAX(collation) = 'A'
), 'DO 0', 'ALTER TABLE iam_tenant_member ADD INDEX idx_iam_tenant_member_version (tenant_id, version)');
PREPARE member_version_stmt FROM @member_version_ddl;
EXECUTE member_version_stmt;
DEALLOCATE PREPARE member_version_stmt;
