-- 既有 IAM 库。仅替换租户审计的预设名称，保留自定义名称、权限码与绑定。
SET NAMES utf8mb4;
START TRANSACTION;
SET @audit_app = (SELECT id FROM iam_application WHERE code='iam-tenant' AND domain='TENANT');
UPDATE iam_menu SET name='组织操作审计', version=version+1
WHERE application_id=@audit_app AND route_name='org.iam.authorization.audit'
  AND kind='PAGE' AND name='组织授权审计';
UPDATE iam_resource SET name='组织操作审计', version=version+1
WHERE application_id=@audit_app AND code='authorization-audit' AND name='组织授权审计';
UPDATE iam_action SET name='查看组织操作审计', version=version+1
WHERE application_id=@audit_app AND code='iam-tenant:authorization-audit:read' AND name='查看组织授权审计';
COMMIT;
