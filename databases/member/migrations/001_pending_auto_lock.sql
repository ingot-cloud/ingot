-- 存量库一次性补丁。先确认无同名列或索引，新装库不执行。
SET NAMES utf8mb4;
ALTER TABLE fw_security_account_lock_state
    ADD COLUMN pending_auto_lock_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL
        COMMENT '待应用的自动锁定变更ID' AFTER user_type,
    ADD KEY idx_pending_auto_lock (pending_auto_lock_id);
