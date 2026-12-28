-- P2 仅扩展。先核实当前表结构，保留旧过期表及索引，不回缩已有哈希。
SET time_zone = '+00:00';
SET @p2_ddl = IF((SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.columns
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='fw_security_password_history'
    AND COLUMN_NAME='password_hash') < 300,
    'ALTER TABLE fw_security_password_history MODIFY password_hash VARCHAR(300) NOT NULL COMMENT ''不可逆密码哈希，禁止作为响应明文返回''', 'DO 0');
PREPARE p2_stmt FROM @p2_ddl;
EXECUTE p2_stmt;
DEALLOCATE PREPARE p2_stmt;
SET @p2_ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='iam_account' AND COLUMN_NAME='password_grace_state'),
    'DO 0', 'ALTER TABLE iam_account ADD password_grace_state JSON NULL COMMENT ''当前密码周期宽限状态，含历史已用数及至多32条操作摘要，未消耗时为空'' AFTER password_changed_at');
PREPARE p2_stmt FROM @p2_ddl;
EXECUTE p2_stmt;
DEALLOCATE PREPARE p2_stmt;
