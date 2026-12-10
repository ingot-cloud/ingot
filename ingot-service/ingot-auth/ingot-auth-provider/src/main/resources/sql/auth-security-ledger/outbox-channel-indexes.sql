-- 分别限制待办和过期租约的锁定扫描范围。两个索引作为一个原子 DDL 发布。
ALTER TABLE auth_security_outbox
  ADD INDEX ix_outbox_channel_due (authority_incarnation,outbox_channel,status,available_at,id),
  ADD INDEX ix_outbox_channel_lease (authority_incarnation,outbox_channel,status,lease_until,id),
  ALGORITHM=INPLACE, LOCK=NONE;
