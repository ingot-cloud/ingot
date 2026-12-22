-- 停止所有审计写入和归档任务。先核对已清理记录及备份，禁止在旧版权限依据缺失时降级。
-- 以下检查必须为 0，否则需要从备份恢复已过期自授权证据。使用遇错即停的客户端。
START TRANSACTION;
INSERT INTO iam_authorization_audit (id,event_id,actor_account_id,actor_member_id,domain,tenant_id,target_type,target_id,change_type,safe_before,safe_after,revisions,delegation_id,assignment_id,trace_id,occurred_at,delivered_at)
SELECT id,event_id,actor_account_id,actor_member_id,domain,tenant_id,target_type,target_id,change_type,safe_before,safe_after,revisions,delegation_id,assignment_id,trace_id,occurred_at,delivered_at FROM iam_authorization_audit_archive;
CREATE TEMPORARY TABLE verify_audit_restore (missing BIGINT CHECK (missing=0));
INSERT INTO verify_audit_restore
SELECT COUNT(*) FROM iam_assignment_provenance p JOIN iam_role_assignment a ON a.id=p.assignment_id
 WHERE p.self_assigned AND NOT EXISTS (SELECT 1 FROM iam_authorization_audit e
    WHERE e.domain='PLATFORM' AND e.target_type='assignment'
      AND e.target_id=CAST(a.id AS CHAR(24)) AND e.actor_member_id=a.platform_member_id);
DROP TEMPORARY TABLE verify_audit_restore;
DELETE FROM iam_authorization_audit_archive;
UPDATE iam_menu SET name='平台授权审计'
 WHERE route_name='platform.iam.authorization.audit' AND name='平台操作审计';
COMMIT;
