-- 005 只扩展索引，重复安装前按安装清单核验结构，不回写旧任务。
ALTER TABLE auth_security_operation
  ADD INDEX ix_operation_confirmation (authority_incarnation,status,lease_until,id),
  ALGORITHM=INPLACE, LOCK=NONE;
ALTER TABLE auth_security_outbox
  ADD INDEX ix_outbox_done_channel (authority_incarnation,outbox_channel,status,updated_at,id),
  ADD INDEX ix_outbox_operation (authority_incarnation,operation_id,id),
  ALGORITHM=INPLACE, LOCK=NONE;
ALTER TABLE auth_security_binding
  ADD INDEX ix_binding_context (authority_incarnation,current_context,id),
  ALGORITHM=INPLACE, LOCK=NONE;
