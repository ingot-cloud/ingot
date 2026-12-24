-- 仅用于原有文件日志页的升级库，在恢复旧管理台前执行。新装库不动。
START TRANSACTION;
SET @audit_app = (SELECT id FROM iam_application WHERE code='iam-platform');
SET @file_read = (SELECT id FROM iam_action WHERE application_id=@audit_app AND code='iam-platform:file-audit:read');
SET @old_page = (SELECT menu_id FROM iam_menu_action ma JOIN iam_menu m ON m.id=ma.menu_id
  WHERE m.application_id=@audit_app AND m.route_name='platform.settings.file.audits' AND ma.action_id=@file_read);
INSERT INTO iam_menu_action (application_id,menu_id,action_id)
SELECT @audit_app, m.id, @file_read FROM iam_menu m
WHERE m.application_id=@audit_app AND m.route_name='platform.file.center' AND @old_page IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM iam_menu_action ma WHERE ma.menu_id=m.id AND ma.action_id=@file_read);
UPDATE iam_menu SET enabled=TRUE, version=version+1 WHERE id=@old_page AND NOT enabled;
DELETE ma FROM iam_menu_action ma JOIN iam_menu m ON m.id=ma.menu_id
WHERE m.application_id=@audit_app AND m.route_name IN ('platform.iam.manage','platform.iam.authorization.audit')
  AND ma.action_id=@file_read AND @old_page IS NOT NULL;
COMMIT;
