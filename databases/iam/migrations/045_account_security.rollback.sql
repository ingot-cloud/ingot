-- 兼容性回退只读检查。保留待锁引用和可空日期，不向旧版开放流量。
-- 暂停新失败通知，保留补偿消费者。待处理不为零时禁止停用补偿或移除列。
SELECT COUNT(*) AS pending_auto_locks FROM fw_security_account_lock_state WHERE pending_auto_lock_id IS NOT NULL;
SELECT COUNT(*) AS never_expiring FROM fw_security_password_expiration WHERE expires_at IS NULL;
