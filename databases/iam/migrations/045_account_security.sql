-- 存量库一次性补丁。先确认无同名列或索引，新装库不执行。
SET NAMES utf8mb4;
ALTER TABLE fw_security_account_lock_state
    ADD COLUMN pending_auto_lock_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL
        COMMENT '待应用的自动锁定变更ID' AFTER user_type,
    ADD KEY idx_pending_auto_lock (pending_auto_lock_id);

-- 两个 ALTER 各自提交。中断后按列和索引状态继续，禁止重复执行前一个 ALTER。
ALTER TABLE fw_security_password_expiration
    MODIFY COLUMN expires_at DATETIME DEFAULT NULL COMMENT '到期时间点，UTC，NULL为永不过期';
