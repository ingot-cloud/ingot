-- 006 仅用于恢复期截止后的受限密文擦除，不改变授权、业务截止或控制版本。
ALTER TABLE auth_security_operation
  ADD INDEX ix_operation_recovery (authority_incarnation,recovery_expires_at,id),
  ALGORITHM=INPLACE, LOCK=NONE;
