-- 兼容性回退只读检查。保留可空列与索引，不删除账号锁或计数。非零需先排查混用。
SELECT COUNT(*) AS unexpected_pending_locks FROM fw_security_account_lock_state WHERE pending_auto_lock_id IS NOT NULL;
