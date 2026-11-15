-- 安全账本结构v1的增量保留索引；仅执行一次，不修改已应用001或控制记录。
-- DDL部署在应用作业启用之前；回滚保留索引，无身份回退或删除表步骤。
ALTER TABLE auth_security_binding ADD INDEX ix_binding_retention (authority_incarnation,expires_at,id);
ALTER TABLE auth_security_context ADD INDEX ix_context_retention (authority_incarnation,expires_at,id);
ALTER TABLE auth_security_session ADD INDEX ix_session_retention (authority_incarnation,expires_at,id);
ALTER TABLE auth_security_token ADD INDEX ix_token_retention (authority_incarnation,expires_at,id);
ALTER TABLE auth_security_operation ADD INDEX ix_operation_retention (authority_incarnation,expires_at,id);
ALTER TABLE auth_security_outbox ADD INDEX ix_outbox_retention (authority_incarnation,status,updated_at,id);
ALTER TABLE auth_security_signing_key ADD INDEX ix_signing_retention (authority_incarnation,status,retire_after,id);
