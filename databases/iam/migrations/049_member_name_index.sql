-- 已有 IAM 库的显示名覆盖索引。必须包含完整姓名，拒绝同名但列顺序或前缀长度不同的定义。
SET @member_name_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema = DATABASE() AND table_name = 'iam_tenant_member'
       AND index_name = 'idx_iam_tenant_member_name'
     GROUP BY index_name
    HAVING GROUP_CONCAT(column_name ORDER BY seq_in_index) = 'tenant_id,display_name'
       AND COUNT(*) = 2 AND COUNT(sub_part) = 0 AND MIN(non_unique) = 1 AND MIN(is_visible) = 'YES'
       AND MIN(index_type) = 'BTREE' AND MIN(collation) = 'A' AND MAX(collation) = 'A'
), 'DO 0', 'ALTER TABLE iam_tenant_member ADD INDEX idx_iam_tenant_member_name (tenant_id, display_name)');
PREPARE member_name_stmt FROM @member_name_ddl;
EXECUTE member_name_stmt;
DEALLOCATE PREPARE member_name_stmt;
