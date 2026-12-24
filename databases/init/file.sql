-- FC1 新项目独立库。时间均为 UTC epoch 毫秒。敏感令牌仅存摘要。
/*!40101 SET NAMES utf8mb4 */;
CREATE TABLE IF NOT EXISTS file_upload (
  upload_id VARCHAR(36) PRIMARY KEY, file_id VARCHAR(36) NOT NULL UNIQUE, actor_key VARCHAR(480) NOT NULL,
  source_id VARCHAR(100) NOT NULL, declaration TEXT NOT NULL, grant_json TEXT NOT NULL,
  state VARCHAR(20) NOT NULL, expires_at BIGINT NOT NULL, digest CHAR(64), received BIGINT NOT NULL,
  INDEX upload_expiry (state, expires_at)
);
CREATE TABLE IF NOT EXISTS file_object (
  file_id VARCHAR(36) PRIMARY KEY, state VARCHAR(16) NOT NULL, content_version BIGINT NOT NULL,
  owner_key VARCHAR(480) NOT NULL, expires_at BIGINT, reservation VARCHAR(36), created_at BIGINT NOT NULL
);
CREATE TABLE IF NOT EXISTS file_reference (
  key_hash CHAR(64) PRIMARY KEY, business_key TEXT NOT NULL, generation BIGINT NOT NULL,
  ref_id VARCHAR(36) UNIQUE, file_id VARCHAR(36), source_id VARCHAR(100) NOT NULL, INDEX refs (file_id)
);
CREATE TABLE IF NOT EXISTS file_inbox (
  event_id VARCHAR(36) PRIMARY KEY, key_hash CHAR(64) NOT NULL, generation BIGINT NOT NULL,
  payload TEXT NOT NULL, applied BOOLEAN NOT NULL, conflict BOOLEAN NOT NULL DEFAULT false, UNIQUE (key_hash,generation)
);
CREATE TABLE IF NOT EXISTS file_operation (
  request_id CHAR(64) PRIMARY KEY, actor_key VARCHAR(480) NOT NULL, intent_digest CHAR(64) NOT NULL,
  upload_id VARCHAR(36) NOT NULL, kind VARCHAR(12) NOT NULL,
  state VARCHAR(20) NOT NULL, result_json TEXT, error_code VARCHAR(80), changed_at BIGINT NOT NULL,
  phase VARCHAR(16) NOT NULL, lease_version BIGINT NOT NULL, lease_until BIGINT NOT NULL,
  active_key VARCHAR(64) UNIQUE, INDEX pending_upload (upload_id,state,lease_until)
);
CREATE TABLE IF NOT EXISTS file_variant (
  file_id VARCHAR(36) NOT NULL, content_version BIGINT NOT NULL, variant VARCHAR(24) NOT NULL,
  encoding_version INT NOT NULL, bytes BIGINT NOT NULL, digest CHAR(64), lease_until BIGINT NOT NULL,
  PRIMARY KEY (file_id,content_version,variant,encoding_version)
);
CREATE TABLE IF NOT EXISTS file_ticket (
  token_hash CHAR(64) PRIMARY KEY, request_id VARCHAR(128) NOT NULL, method VARCHAR(8) NOT NULL,
  command_json TEXT NOT NULL, expires_at BIGINT NOT NULL, INDEX ticket_expiry (expires_at)
);
-- 无正文预检先按全局 8 路、128 MiB 预留。空槽唯一，过期或原持有者释放后可再分配。
CREATE TABLE IF NOT EXISTS file_put_slot (
  slot_id INT PRIMARY KEY, token_hash CHAR(64), upload_id VARCHAR(36), units INT NOT NULL, expires_at BIGINT NOT NULL
);
INSERT INTO file_put_slot SELECT 0,NULL,NULL,0,0 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_put_slot WHERE slot_id=0);
INSERT INTO file_put_slot SELECT 1,NULL,NULL,0,0 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_put_slot WHERE slot_id=1);
INSERT INTO file_put_slot SELECT 2,NULL,NULL,0,0 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_put_slot WHERE slot_id=2);
INSERT INTO file_put_slot SELECT 3,NULL,NULL,0,0 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_put_slot WHERE slot_id=3);
INSERT INTO file_put_slot SELECT 4,NULL,NULL,0,0 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_put_slot WHERE slot_id=4);
INSERT INTO file_put_slot SELECT 5,NULL,NULL,0,0 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_put_slot WHERE slot_id=5);
INSERT INTO file_put_slot SELECT 6,NULL,NULL,0,0 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_put_slot WHERE slot_id=6);
INSERT INTO file_put_slot SELECT 7,NULL,NULL,0,0 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_put_slot WHERE slot_id=7);
CREATE TABLE IF NOT EXISTS file_replay (
  nonce CHAR(64) PRIMARY KEY, expires_at BIGINT NOT NULL, INDEX replay_expiry (expires_at)
);

-- 导出操作与预留的对应关系。任何未确认的来源裁决均保留预留。
CREATE TABLE IF NOT EXISTS file_artifact (
  upload_id VARCHAR(36) PRIMARY KEY, operation_id VARCHAR(36) NOT NULL UNIQUE,
  task_id VARCHAR(36) NOT NULL, next_check BIGINT NOT NULL, INDEX artifact_check(next_check)
);

-- 只有通过图片声明检查的上传才创建任务。租约过期后可重新调度。
CREATE TABLE IF NOT EXISTS file_image_job (
  file_id VARCHAR(36) PRIMARY KEY, next_run BIGINT NOT NULL, failures INT NOT NULL,
  INDEX image_due(next_run,file_id)
);
-- 同一原件只允许一名写入者。租约到期只能核实原件，不能覆盖或释放预留。
CREATE TABLE IF NOT EXISTS file_variant_put (
  file_id VARCHAR(36) NOT NULL, variant VARCHAR(24) NOT NULL, digest CHAR(64) NOT NULL, bytes BIGINT NOT NULL,
  next_check BIGINT NOT NULL, PRIMARY KEY(file_id,variant), INDEX variant_due(next_check)
);
CREATE TABLE IF NOT EXISTS file_expiry_check (
  upload_id VARCHAR(36) PRIMARY KEY, next_check BIGINT NOT NULL, attempts INT NOT NULL, INDEX expiry_due(next_check)
);
CREATE TABLE IF NOT EXISTS file_put (
  upload_id VARCHAR(36) PRIMARY KEY, writer_id VARCHAR(36) NOT NULL,
  next_check BIGINT NOT NULL, attempts INT NOT NULL, INDEX put_due(next_check)
);
-- 冲突与原始收件分离，避免回滚告警或污染已确认的事实。
CREATE TABLE IF NOT EXISTS file_reference_conflict (
  fingerprint CHAR(64) PRIMARY KEY, key_hash CHAR(64) NOT NULL, generation BIGINT NOT NULL,
  first_seen BIGINT NOT NULL, last_seen BIGINT NOT NULL, occurrences BIGINT NOT NULL,
  INDEX conflict_key(key_hash,generation)
);

-- 平台治理与内容版本分离。每次业务绑定、策略或状态变化均更新治理版本。
CREATE TABLE IF NOT EXISTS file_policy (
  policy_id VARCHAR(64) PRIMARY KEY, purpose VARCHAR(40) NOT NULL, revision BIGINT NOT NULL,
  settings TEXT NOT NULL, access_limit VARCHAR(12) NOT NULL, orphan_days INT NOT NULL, INDEX policy_purpose(purpose)
);
-- 空间登记只保存部署别名。默认空间的驱动由受管配置提供。
CREATE TABLE IF NOT EXISTS file_storage (
  storage_id VARCHAR(36) PRIMARY KEY, revision BIGINT NOT NULL, display_name VARCHAR(200) NOT NULL,
  driver VARCHAR(12), config_ref VARCHAR(64) NOT NULL UNIQUE, status VARCHAR(16) NOT NULL,
  quota_bytes BIGINT, used_bytes BIGINT NOT NULL, reserved_bytes BIGINT NOT NULL, created_at BIGINT NOT NULL
);
INSERT INTO file_storage SELECT 'default',1,'默认私有空间',NULL,'primary','ACTIVE',NULL,0,0,0
  FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_storage WHERE storage_id='default');
-- 空串专指平台归属，避免 MySQL UNIQUE 允许多个 NULL。revision=0 表示未显式设置配额。
CREATE TABLE IF NOT EXISTS file_quota (
  quota_id VARCHAR(36) PRIMARY KEY, storage_id VARCHAR(36) NOT NULL, tenant_key VARCHAR(32) NOT NULL,
  revision BIGINT NOT NULL, limit_bytes BIGINT, used_bytes BIGINT NOT NULL, reserved_bytes BIGINT NOT NULL,
  created_at BIGINT NOT NULL, UNIQUE(storage_id,tenant_key)
);
CREATE TABLE IF NOT EXISTS file_catalog (
  storage_id VARCHAR(36) NOT NULL DEFAULT 'default', used_bytes BIGINT NOT NULL DEFAULT 0,
  reserved_bytes BIGINT NOT NULL DEFAULT 0, INDEX storage_owner(storage_id,tenant_id),
  file_id VARCHAR(36) PRIMARY KEY, revision BIGINT NOT NULL, resource_code VARCHAR(128) NOT NULL,
  tenant_id VARCHAR(32), uploader_id VARCHAR(32), filename VARCHAR(200) NOT NULL, media VARCHAR(160) NOT NULL,
  byte_count BIGINT NOT NULL, policy_id VARCHAR(64) NOT NULL, access_mode VARCHAR(12),
  starts_at BIGINT, ends_at BIGINT, updated_at BIGINT NOT NULL, orphan_at BIGINT,
  trashed_at BIGINT, purge_after BIGINT, retain_until BIGINT, public_id VARCHAR(36) UNIQUE,
  publication BIGINT NOT NULL DEFAULT 0, published BOOLEAN NOT NULL DEFAULT FALSE, cleanup_id VARCHAR(36),
  INDEX policy_files(policy_id,file_id), INDEX directory_scope(resource_code,tenant_id,policy_id), INDEX cleanup_due(purge_after,orphan_at)
);
CREATE TABLE IF NOT EXISTS file_link_history (
  file_id VARCHAR(36) NOT NULL, key_hash CHAR(64) NOT NULL, bound_at BIGINT NOT NULL,
  resource_code VARCHAR(128) NOT NULL, tenant_id VARCHAR(32),
  PRIMARY KEY(file_id,key_hash)
);
CREATE TABLE IF NOT EXISTS file_policy_preview (
  preview_id VARCHAR(36) PRIMARY KEY, actor_hash CHAR(64) NOT NULL, policy_id VARCHAR(64) NOT NULL,
  draft_hash CHAR(64) NOT NULL, impact_hash CHAR(64) NOT NULL, expires_at BIGINT NOT NULL, INDEX preview_due(expires_at)
);
CREATE TABLE IF NOT EXISTS file_audit (
  audit_id VARCHAR(36) PRIMARY KEY, occurred_at BIGINT NOT NULL, request_id VARCHAR(64) NOT NULL,
  actor_id VARCHAR(100) NOT NULL, file_id VARCHAR(36), action_code VARCHAR(48) NOT NULL,
  outcome VARCHAR(20) NOT NULL, reason_text VARCHAR(200),
  INDEX audit_cursor(occurred_at,audit_id), INDEX audit_file(file_id), INDEX audit_request(request_id)
);
CREATE TABLE IF NOT EXISTS file_storage_audit (
  audit_id VARCHAR(36) PRIMARY KEY, storage_id VARCHAR(36) NOT NULL, tenant_id VARCHAR(32)
);
CREATE TABLE IF NOT EXISTS file_policy_audit (
  audit_id VARCHAR(36) PRIMARY KEY, policy_id VARCHAR(64) NOT NULL, changes_json TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS file_audit_archive (
  audit_id VARCHAR(36) PRIMARY KEY, occurred_at BIGINT NOT NULL, request_id VARCHAR(64) NOT NULL,
  actor_id VARCHAR(100) NOT NULL, file_id VARCHAR(36), action_code VARCHAR(48) NOT NULL,
  outcome VARCHAR(20) NOT NULL, reason_text VARCHAR(200),
  storage_id VARCHAR(36), tenant_id VARCHAR(32), policy_id VARCHAR(64), changes_json TEXT,
  archived_at BIGINT NOT NULL, INDEX archive_expiry(archived_at,audit_id)
);
CREATE TABLE IF NOT EXISTS file_governance_request (
  request_key CHAR(64) PRIMARY KEY, resource_code VARCHAR(48) NOT NULL,
  action_code VARCHAR(48) NOT NULL, targets TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS file_cleanup (
  job_id VARCHAR(36) PRIMARY KEY, file_id VARCHAR(36) NOT NULL, revision BIGINT NOT NULL,
  actor_id VARCHAR(100) NOT NULL, request_id VARCHAR(64) NOT NULL, job_state VARCHAR(16) NOT NULL,
  job_kind VARCHAR(16) NOT NULL, next_run BIGINT NOT NULL, attempts INT NOT NULL, error_code VARCHAR(64),
  INDEX cleanup_queue(job_state,next_run), INDEX cleanup_file(file_id,revision)
);
INSERT INTO file_policy SELECT 'MEMBER_AVATAR','MEMBER_AVATAR',1,'{"name":"默认成员头像","access":"PRIVATE","allowShare":false,"allowedTypes":["image/jpeg","image/webp","image/png"],"maxBytes":5242880,"sizes":["SMALL","MEDIUM","LARGE"],"uploadTtlSeconds":1800,"shareMaxSeconds":0,"orphanDays":7,"trashDays":7}','PRIVATE',7 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_policy WHERE policy_id='MEMBER_AVATAR');
INSERT INTO file_policy SELECT 'MEMBER_AVATAR_STRICT','MEMBER_AVATAR',1,'{"name":"受限成员头像","access":"PRIVATE","allowShare":false,"allowedTypes":["image/jpeg","image/webp","image/png"],"maxBytes":5242880,"sizes":["SMALL","MEDIUM","LARGE"],"uploadTtlSeconds":600,"shareMaxSeconds":0,"orphanDays":7,"trashDays":7}','PRIVATE',7 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_policy WHERE policy_id='MEMBER_AVATAR_STRICT');
INSERT INTO file_policy SELECT 'TENANT_LOGO','TENANT_LOGO',1,'{"name":"默认组织标志","access":"PRIVATE","allowShare":false,"allowedTypes":["image/jpeg","image/webp","image/png"],"maxBytes":5242880,"sizes":["SMALL","MEDIUM","LARGE"],"uploadTtlSeconds":1800,"shareMaxSeconds":0,"orphanDays":7,"trashDays":7}','PRIVATE',7 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_policy WHERE policy_id='TENANT_LOGO');
INSERT INTO file_policy SELECT 'TENANT_LOGO_STRICT','TENANT_LOGO',1,'{"name":"受限组织标志","access":"PRIVATE","allowShare":false,"allowedTypes":["image/jpeg","image/webp","image/png"],"maxBytes":5242880,"sizes":["SMALL","MEDIUM","LARGE"],"uploadTtlSeconds":600,"shareMaxSeconds":0,"orphanDays":7,"trashDays":7}','PRIVATE',7 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_policy WHERE policy_id='TENANT_LOGO_STRICT');
INSERT INTO file_policy SELECT 'APPLICATION_ICON','APPLICATION_ICON',1,'{"name":"默认应用图标","access":"PRIVATE","allowShare":false,"allowedTypes":["image/jpeg","image/webp","image/png"],"maxBytes":5242880,"sizes":["SMALL","MEDIUM","LARGE"],"uploadTtlSeconds":1800,"shareMaxSeconds":0,"orphanDays":7,"trashDays":7}','PRIVATE',7 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_policy WHERE policy_id='APPLICATION_ICON');
INSERT INTO file_policy SELECT 'APPLICATION_ICON_STRICT','APPLICATION_ICON',1,'{"name":"受限应用图标","access":"PRIVATE","allowShare":false,"allowedTypes":["image/jpeg","image/webp","image/png"],"maxBytes":5242880,"sizes":["SMALL","MEDIUM","LARGE"],"uploadTtlSeconds":600,"shareMaxSeconds":0,"orphanDays":7,"trashDays":7}','PRIVATE',7 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_policy WHERE policy_id='APPLICATION_ICON_STRICT');
INSERT INTO file_policy SELECT 'EXPORT_FILE','EXPORT_FILE',1,'{"name":"默认导出文件","access":"PRIVATE","allowShare":false,"allowedTypes":["application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"],"maxBytes":1073741824,"sizes":[],"uploadTtlSeconds":1800,"shareMaxSeconds":0,"orphanDays":7,"trashDays":7}','PRIVATE',7 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_policy WHERE policy_id='EXPORT_FILE');
INSERT INTO file_policy SELECT 'EXPORT_FILE_STRICT','EXPORT_FILE',1,'{"name":"受限导出文件","access":"PRIVATE","allowShare":false,"allowedTypes":["application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"],"maxBytes":1073741824,"sizes":[],"uploadTtlSeconds":600,"shareMaxSeconds":0,"orphanDays":7,"trashDays":7}','PRIVATE',7 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_policy WHERE policy_id='EXPORT_FILE_STRICT');
INSERT INTO file_policy SELECT 'IMPORT_FILE','IMPORT_FILE',1,'{"name":"默认导入文件","access":"PRIVATE","allowShare":false,"allowedTypes":["application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"],"maxBytes":1073741824,"sizes":[],"uploadTtlSeconds":1800,"shareMaxSeconds":0,"orphanDays":7,"trashDays":7}','PRIVATE',7 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_policy WHERE policy_id='IMPORT_FILE');
INSERT INTO file_policy SELECT 'IMPORT_FILE_STRICT','IMPORT_FILE',1,'{"name":"受限导入文件","access":"PRIVATE","allowShare":false,"allowedTypes":["application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"],"maxBytes":1073741824,"sizes":[],"uploadTtlSeconds":600,"shareMaxSeconds":0,"orphanDays":7,"trashDays":7}','PRIVATE',7 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_policy WHERE policy_id='IMPORT_FILE_STRICT');
INSERT INTO file_policy SELECT 'BUSINESS_ATTACHMENT','BUSINESS_ATTACHMENT',1,'{"name":"默认业务附件","access":"PRIVATE","allowShare":false,"allowedTypes":["image/jpeg","image/webp","image/png","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","application/pdf"],"maxBytes":67108864,"sizes":["SMALL","MEDIUM","LARGE"],"uploadTtlSeconds":1800,"shareMaxSeconds":0,"orphanDays":7,"trashDays":7}','PRIVATE',7 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_policy WHERE policy_id='BUSINESS_ATTACHMENT');
INSERT INTO file_policy SELECT 'BUSINESS_ATTACHMENT_STRICT','BUSINESS_ATTACHMENT',1,'{"name":"受限业务附件","access":"PRIVATE","allowShare":false,"allowedTypes":["image/jpeg","image/webp","image/png","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","application/pdf"],"maxBytes":67108864,"sizes":["SMALL","MEDIUM","LARGE"],"uploadTtlSeconds":600,"shareMaxSeconds":0,"orphanDays":7,"trashDays":7}','PRIVATE',7 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_policy WHERE policy_id='BUSINESS_ATTACHMENT_STRICT');
INSERT INTO file_policy SELECT 'PUBLIC_RESOURCE','PUBLIC_RESOURCE',1,'{"name":"默认公开资源","access":"PUBLIC","allowShare":false,"allowedTypes":["image/jpeg","image/webp","image/png","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","application/pdf"],"maxBytes":67108864,"sizes":["SMALL","MEDIUM","LARGE"],"uploadTtlSeconds":1800,"shareMaxSeconds":0,"orphanDays":7,"trashDays":7}','PUBLIC',7 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_policy WHERE policy_id='PUBLIC_RESOURCE');
INSERT INTO file_policy SELECT 'PUBLIC_RESOURCE_STRICT','PUBLIC_RESOURCE',1,'{"name":"受限公开资源","access":"PRIVATE","allowShare":false,"allowedTypes":["image/jpeg","image/webp","image/png","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","application/pdf"],"maxBytes":67108864,"sizes":["SMALL","MEDIUM","LARGE"],"uploadTtlSeconds":600,"shareMaxSeconds":0,"orphanDays":7,"trashDays":7}','PRIVATE',7 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM file_policy WHERE policy_id='PUBLIC_RESOURCE_STRICT');

-- 新系统受管桶。迁移副本与当前目录分别入账，源副本在回退窗口内仍占源额度。
CREATE TABLE IF NOT EXISTS file_migration (
  job_id VARCHAR(36) PRIMARY KEY, source_id VARCHAR(36) NOT NULL, target_id VARCHAR(36) NOT NULL,
  source_bucket CHAR(64) NOT NULL, target_bucket CHAR(64) NOT NULL, actor_id VARCHAR(100) NOT NULL,
  request_id VARCHAR(36) NOT NULL, job_state VARCHAR(16) NOT NULL, next_run BIGINT NOT NULL,
  worker_id VARCHAR(36), error_code VARCHAR(40), INDEX due(job_state,next_run)
);
CREATE TABLE IF NOT EXISTS file_migration_item (
  job_id VARCHAR(36) NOT NULL, file_id VARCHAR(36) NOT NULL, revision BIGINT NOT NULL,
  content_version BIGINT NOT NULL, digest CHAR(64) NOT NULL, item_state VARCHAR(16) NOT NULL,
  PRIMARY KEY(job_id,file_id), INDEX working(file_id,item_state)
);
CREATE TABLE IF NOT EXISTS file_replica (
  storage_id VARCHAR(36) NOT NULL, file_id VARCHAR(36) NOT NULL, tenant_id VARCHAR(32),
  used_bytes BIGINT NOT NULL, reserved_bytes BIGINT NOT NULL, bucket_hash CHAR(64) NOT NULL,
  job_id VARCHAR(36) NOT NULL, retire_at BIGINT, PRIMARY KEY(storage_id,file_id), INDEX retirement(retire_at)
);
CREATE TABLE IF NOT EXISTS file_upload_part (
  upload_id VARCHAR(36) NOT NULL, part_no INT NOT NULL, digest CHAR(64) NOT NULL,
  byte_count INT NOT NULL, payload MEDIUMBLOB NOT NULL, PRIMARY KEY(upload_id,part_no)
);
CREATE TABLE IF NOT EXISTS file_multipart (
  upload_id VARCHAR(36) PRIMARY KEY, actor_hash CHAR(64) NOT NULL, created_at BIGINT NOT NULL,
  INDEX owner_list(actor_hash,created_at)
);
CREATE TABLE IF NOT EXISTS file_share (
  share_id VARCHAR(36) PRIMARY KEY, authority_version CHAR(64) NOT NULL, token_hash CHAR(64) UNIQUE, creator_key VARCHAR(480) NOT NULL,
  account_id VARCHAR(32) NOT NULL, member_id VARCHAR(32) NOT NULL, ref_id VARCHAR(36) NOT NULL,
  file_id VARCHAR(36) NOT NULL, file_version BIGINT NOT NULL, policy_id VARCHAR(64) NOT NULL,
  policy_version BIGINT NOT NULL, generation BIGINT NOT NULL, created_at BIGINT NOT NULL,
  expires_at BIGINT NOT NULL, revision BIGINT NOT NULL, revoked_at BIGINT,
  INDEX share_file(file_id,revoked_at), INDEX share_due(expires_at), INDEX share_created(created_at)
);
CREATE TABLE IF NOT EXISTS file_bucket_binding (
  storage_id VARCHAR(36) PRIMARY KEY, bucket_hash CHAR(64) NOT NULL UNIQUE
);

-- 仅 IAM 签名通道可见，不进入目录、引用、公开访问或分享。到期自动回收孤儿与失败上传。
CREATE TABLE IF NOT EXISTS file_private_workbook (
  id CHAR(36) PRIMARY KEY, expires_at BIGINT NOT NULL, ready BOOLEAN NOT NULL,
  INDEX workbook_expiry (expires_at)
);


-- Shared library schema
CREATE TABLE IF NOT EXISTS fw_audit_outbox (
    event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY COMMENT '来源事件唯一编号',
    payload MEDIUMTEXT NOT NULL COMMENT '待发送的审计事件',
    created_at BIGINT NOT NULL COMMENT '入队时间，UTC 毫秒',
    retry_at BIGINT NOT NULL COMMENT '下次投递时间，UTC 毫秒',
    attempts INT NOT NULL DEFAULT 0 COMMENT '重试次数',
    KEY idx_audit_due (retry_at, created_at, event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='集中审计待投递事件';
