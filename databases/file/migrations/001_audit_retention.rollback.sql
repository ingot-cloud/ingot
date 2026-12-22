-- 先停止新版本写入与调度，备份并检查主键冲突。使用遇错即停的客户端执行。
START TRANSACTION;
INSERT INTO file_audit (audit_id,occurred_at,request_id,actor_id,file_id,action_code,outcome,reason_text)
SELECT audit_id,occurred_at,request_id,actor_id,file_id,action_code,outcome,reason_text FROM file_audit_archive;
INSERT INTO file_storage_audit (audit_id,storage_id,tenant_id)
SELECT audit_id,storage_id,tenant_id FROM file_audit_archive WHERE storage_id IS NOT NULL;
INSERT INTO file_policy_audit (audit_id,policy_id,changes_json)
SELECT audit_id,policy_id,changes_json FROM file_audit_archive WHERE policy_id IS NOT NULL;
DELETE FROM file_audit_archive;
COMMIT;
