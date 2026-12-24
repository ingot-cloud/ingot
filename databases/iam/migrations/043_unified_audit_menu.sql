-- 042 后，先发布支持单一来源的新管理台。仅移动菜单绑定，保留旧页及角色授权。
START TRANSACTION;
SET @audit_app = (SELECT id FROM iam_application WHERE code='iam-platform');
SET @file_read = (SELECT id FROM iam_action WHERE application_id=@audit_app AND code='iam-platform:file-audit:read');
SET @audit_page = (SELECT id FROM iam_menu WHERE application_id=@audit_app
  AND route_name='platform.iam.authorization.audit' AND access_mode='ACTION' AND match_mode='ANY' AND enabled);
INSERT INTO iam_menu_action (application_id,menu_id,action_id)
SELECT @audit_app, m.id, @file_read FROM iam_menu m
WHERE m.application_id=@audit_app AND m.route_name IN ('platform.iam.manage','platform.iam.authorization.audit')
  AND @file_read IS NOT NULL AND @audit_page IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM iam_menu_action ma WHERE ma.menu_id=m.id AND ma.action_id=@file_read);
UPDATE iam_menu SET enabled=FALSE, version=version+1
WHERE application_id=@audit_app AND route_name='platform.settings.file.audits' AND enabled
  AND @file_read IS NOT NULL AND @audit_page IS NOT NULL;
DELETE ma FROM iam_menu_action ma JOIN iam_menu m ON m.id=ma.menu_id
WHERE m.application_id=@audit_app AND m.route_name='platform.file.center' AND ma.action_id=@file_read
  AND @audit_page IS NOT NULL;
COMMIT;
