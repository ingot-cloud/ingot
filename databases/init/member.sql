-- Member 空库初装。在已经选定的目标库中执行，不删除、不创建、不切换数据库。
-- 只写入内置角色 role_member_user。共享表定义由 generate_framework_databases.py 从框架 schema.sql 同步。
-- 已有库的升级不重复执行本文件。

SET time_zone = '+00:00';
CREATE TABLE IF NOT EXISTS fw_security_account_lock_state (
  id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '安全框架账号锁定状态记录标识；数据库自增',
  user_id         BIGINT       NOT NULL COMMENT '被锁定的安全用户ID，与user_type共同唯一标识用户',
  user_type       VARCHAR(20)  NOT NULL DEFAULT '0' COMMENT '安全用户类型，对应UserTypeEnum：0系统账号、1会员账号',

  -- 锁定状态
  locked          TINYINT(1)   NOT NULL DEFAULT 0     COMMENT '是否锁定（0-否 1-是）',
  lock_type       VARCHAR(20)  DEFAULT NULL            COMMENT '锁定类型（MANUAL-手动 AUTO-自动）',
  lock_reason_code   VARCHAR(50)  DEFAULT NULL         COMMENT '锁定原因代码',
  lock_reason_detail VARCHAR(500) DEFAULT NULL         COMMENT '锁定原因详情',

  -- 锁定时间信息
  locked_at       DATETIME     DEFAULT NULL COMMENT '锁定时间；时间点按UTC保存',
  locked_until    DATETIME     DEFAULT NULL COMMENT '锁定到期时间（NULL=永久锁定）；时间点按UTC保存',

  -- 操作信息（手动锁定时填写）
  operator_id     BIGINT       DEFAULT NULL            COMMENT '操作人ID',
  operator_name   VARCHAR(64)  DEFAULT NULL            COMMENT '操作人姓名',

  -- 登录失败计数
  failed_login_count INT        NOT NULL DEFAULT 0    COMMENT '连续登录失败次数',
  last_failed_at  DATETIME     DEFAULT NULL COMMENT '最后一次失败时间；时间点按UTC保存',

  -- 时间戳
  created_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录创建时间点，UTC',
  updated_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '记录最后更新时间点，UTC',

  PRIMARY KEY (id),
  UNIQUE KEY uk_user_id_type (user_id, user_type)       COMMENT '用户ID + 用户类型联合唯一',
  KEY idx_locked (locked, locked_until) USING BTREE     COMMENT '锁定状态 + 到期时间索引（自动解锁任务使用）'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='账号锁定状态表；所属模块：ingot-security-account-adapter';

CREATE TABLE IF NOT EXISTS `fw_id_leaf_alloc` (
  `biz_tag` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '' COMMENT 'Leaf业务号段名称，不同业务独立分配',
  `max_id` bigint NOT NULL DEFAULT '1' COMMENT '已分配号段的最大ID高水位，更新必须保持发号原子性',
  `step` int NOT NULL COMMENT '每次申请的号段长度',
  `description` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT '业务说明，可空',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '号段高水位最近更新时间点，UTC',
  PRIMARY KEY (`biz_tag`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='Leaf业务号段分配高水位；所属模块：ingot-id';

CREATE TABLE `member_permission` (
  `id` bigint unsigned NOT NULL COMMENT 'ID',
  `pid` bigint unsigned NOT NULL DEFAULT '0' COMMENT '父ID',
  `name` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '权限名称',
  `code` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '权限编码',
  `type` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '类型',
  `status` char(1) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci NOT NULL DEFAULT '0' COMMENT '状态, 0:正常，9:禁用',
  `remark` varchar(255) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci DEFAULT '' COMMENT '备注',
  `created_at` datetime DEFAULT NULL COMMENT '创建日期',
  `updated_at` datetime DEFAULT NULL COMMENT '更新日期',
  `deleted_at` datetime DEFAULT NULL COMMENT '删除日期',
  PRIMARY KEY (`id`),
  KEY `idx_code` (`code`) USING BTREE COMMENT '编码'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `member_role` (
  `id` bigint unsigned NOT NULL COMMENT 'ID',
  `pid` bigint NOT NULL DEFAULT '0' COMMENT '组ID',
  `name` varchar(50) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci NOT NULL DEFAULT '' COMMENT '角色名称',
  `code` varchar(50) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci NOT NULL DEFAULT '' COMMENT '角色编码',
  `built_in` tinyint(1) NOT NULL DEFAULT '0' COMMENT '是否内置',
  `status` char(1) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci NOT NULL DEFAULT '0' COMMENT '状态, 0:正常，9:禁用',
  `created_at` datetime DEFAULT NULL COMMENT '创建日期',
  `updated_at` datetime DEFAULT NULL COMMENT '更新日期',
  `deleted_at` datetime DEFAULT NULL COMMENT '删除日期',
  PRIMARY KEY (`id`),
  KEY `idx_code` (`code`) USING BTREE COMMENT '编码'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `member_role_permission` (
  `id` bigint NOT NULL COMMENT 'ID',
  `tenant_id` bigint NOT NULL COMMENT '租户ID',
  `role_id` bigint unsigned NOT NULL COMMENT '角色ID',
  `permission_id` bigint unsigned NOT NULL COMMENT '权限ID',
  PRIMARY KEY (`id`),
  KEY `idx_tenant_role` (`role_id`,`tenant_id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `member_role_user` (
  `id` bigint NOT NULL COMMENT 'ID',
  `role_id` bigint unsigned NOT NULL COMMENT '角色ID',
  `user_id` bigint unsigned NOT NULL COMMENT '用户ID',
  `tenant_id` bigint NOT NULL COMMENT '租户ID',
  PRIMARY KEY (`id`),
  KEY `idx_user` (`user_id`) USING BTREE,
  KEY `idx_role` (`role_id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `member_social_details` (
  `id` bigint unsigned NOT NULL COMMENT 'ID',
  `tenant_id` bigint unsigned NOT NULL COMMENT '租户ID',
  `app_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT 'App ID',
    app_secret VARCHAR(1024) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT 'App Secret（F1 密文）',
  `redirect_url` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT '重定向地址',
  `name` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT '社交名称',
  `type` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT '类型',
  `status` char(1) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci DEFAULT '0' COMMENT '状态, 0:正常，9:禁用',
  `created_at` datetime DEFAULT NULL COMMENT '创建日期',
  `updated_at` datetime DEFAULT NULL COMMENT '更新日期',
  `deleted_at` datetime DEFAULT NULL COMMENT '删除日期',
    CONSTRAINT ck_member_social_details_app_secret_cipher CHECK ((app_secret IS NULL OR app_secret LIKE 'F1.%')),
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `member_user` (
  `id` bigint unsigned NOT NULL COMMENT 'ID',
    username VARCHAR(1024) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '用户名（F1 密文）',
    username_idx CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'username 独立 HMAC 等值索引',
  `password` varchar(300) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci NOT NULL COMMENT '密码',
  `must_change_pwd` tinyint(1) NOT NULL DEFAULT '0' COMMENT '是否必须修改密码（0-否 1-是）',
  `password_changed_at` datetime DEFAULT NULL COMMENT '密码最后修改时间',
  `nickname` varchar(32) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci DEFAULT NULL COMMENT '昵称',
    phone VARCHAR(1024) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '手机号（F1 密文）',
    phone_idx CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT 'phone 独立 HMAC 等值索引',
    phone_last4_idx CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '手机号后四位独立 HMAC 索引',
    email VARCHAR(1024) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '邮件地址（F1 密文）',
    email_idx CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT 'email 独立 HMAC 等值索引',
  `avatar` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT '头像',
  `enabled` tinyint(1) NOT NULL DEFAULT '1' COMMENT '是否启用（0-禁用 1-启用）',
  `locked` tinyint(1) NOT NULL DEFAULT '0' COMMENT '是否锁定（冗余字段，详情见 fw_security_account_lock_state）',
  `last_login_at` datetime DEFAULT NULL COMMENT '最后登录时间',
  `last_login_ip` varchar(64) DEFAULT NULL COMMENT '最后登录IP',
  `version` bigint NOT NULL DEFAULT '0' COMMENT '乐观锁版本号',
  `created_at` datetime DEFAULT NULL COMMENT '创建日期',
  `updated_at` datetime DEFAULT NULL COMMENT '更新日期',
  `deleted_at` datetime DEFAULT NULL COMMENT '删除日期',
    KEY idx_phone_last4 (phone_last4_idx),
    CONSTRAINT ck_member_user_username_cipher CHECK ((username IS NULL OR username LIKE 'F1.%') AND ((username IS NULL) = (username_idx IS NULL))),
    CONSTRAINT ck_member_user_phone_cipher CHECK ((phone IS NULL OR phone LIKE 'F1.%') AND ((phone IS NULL) = (phone_idx IS NULL)) AND ((phone IS NULL) = (phone_last4_idx IS NULL))),
    CONSTRAINT ck_member_user_email_cipher CHECK ((email IS NULL OR email LIKE 'F1.%') AND ((email IS NULL) = (email_idx IS NULL))),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_username` (`username_idx`,(coalesce(`deleted_at`,0))) COMMENT '用户名全局唯一（软删除友好）',
  KEY `idx_phone` (`phone_idx`) USING BTREE COMMENT '手机号',
  KEY `idx_email` (`email_idx`) USING BTREE COMMENT '邮箱',
  KEY `idx_enabled` (`enabled`) USING BTREE COMMENT '启用状态索引',
  KEY `idx_locked` (`locked`) USING BTREE COMMENT '锁定状态索引',
  KEY `idx_last_login` (`last_login_at`) USING BTREE COMMENT '最后登录时间索引'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `member_user_social` (
  `id` bigint NOT NULL COMMENT 'ID',
  `tenant_id` bigint NOT NULL COMMENT '组织ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `type` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '渠道类型',
  `unique_id` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '渠道唯一ID',
  `bind_at` datetime NOT NULL COMMENT '绑定时间',
  PRIMARY KEY (`id`),
  KEY `idx_unique_type_user` (`unique_id`,`type`,`user_id`) USING BTREE COMMENT '渠道用户索引'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `member_user_tenant` (
  `id` bigint NOT NULL COMMENT 'ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `tenant_id` bigint NOT NULL COMMENT '租户ID',
  `main` bit(1) NOT NULL COMMENT '是否为主要租户',
  `name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '租户名称',
  `avatar` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT '头像',
  `created_at` datetime NOT NULL COMMENT '创建时间',
  PRIMARY KEY (`id`),
  KEY `idx_user` (`user_id`) USING BTREE,
  KEY `idx_tenant_user` (`tenant_id`,`user_id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `fw_security_event` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '统一安全事件持久记录记录标识；数据库自增',
  `event_id` varchar(32) DEFAULT NULL COMMENT 'producer 幂等 ID',
  `event_type` varchar(64) NOT NULL COMMENT '事件类型',
  `event_category` varchar(20) NOT NULL COMMENT 'AUTH/ACCOUNT/CREDENTIAL/ACCESS',
  `priority` varchar(16) NOT NULL DEFAULT 'BEST_EFFORT' COMMENT 'BEST_EFFORT/DURABLE',
  `occurred_at` datetime DEFAULT NULL COMMENT '业务发生时间点，UTC',
  `received_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '服务端接收安全事件的时间点，UTC',
  `tenant_id` bigint DEFAULT NULL COMMENT '事件所属租户ID；NULL表示平台事件或未提供租户上下文',
  `user_id` bigint DEFAULT NULL COMMENT '安全事件关联的用户标识，结合user_type解释；可空',
  `user_type` varchar(20) DEFAULT NULL COMMENT '安全用户类型，对应UserTypeEnum：0系统账号、1会员账号',
  `account` varchar(128) DEFAULT NULL COMMENT '事件涉及的账号显示标识，可空',
  `client_id` varchar(64) DEFAULT NULL COMMENT '认证客户端标识，可空',
  `app_id` varchar(64) DEFAULT NULL COMMENT '上报方提供的应用标识，可空',
  `session_id` varchar(64) DEFAULT NULL COMMENT '认证会话标识，可空',
  `device_id` varchar(128) DEFAULT NULL COMMENT '设备标识，可空',
  `client_ip` varchar(64) DEFAULT NULL COMMENT '客户端IP地址，可空',
  `request_uri` varchar(512) DEFAULT NULL COMMENT '触发事件的请求路径，可空',
  `user_agent` varchar(512) DEFAULT NULL COMMENT '客户端User-Agent，可空',
  `result` varchar(20) DEFAULT NULL COMMENT '安全操作结果稳定标识，可空',
  `reason_code` varchar(50) DEFAULT NULL COMMENT '安全事件原因代码，可空',
  `reason_detail` varchar(500) DEFAULT NULL COMMENT '安全事件原因说明，不保存凭证原文',
  `source_module` varchar(64) NOT NULL COMMENT '上报模块',
  `source` varchar(50) DEFAULT NULL COMMENT '安全事件来源渠道或触发来源，可空',
  `operator_id` bigint DEFAULT NULL COMMENT '操作人标识，可空',
  `operator_name` varchar(64) DEFAULT NULL COMMENT '操作人姓名快照，可空',
  `trace_id` varchar(64) DEFAULT NULL COMMENT '请求链路追踪标识，可空',
  `extension` json DEFAULT NULL COMMENT '安全事件扩展JSON，须遵守脱敏白名单',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_event_id` (`event_id`),
  KEY `idx_received_id` (`received_at`,`id`),
  KEY `idx_event_type` (`event_type`,`received_at`),
  KEY `idx_tenant_user` (`tenant_id`,`user_id`),
  KEY `idx_trace` (`trace_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='统一安全事件（canonical）；所属模块：ingot-security-event-store-mysql';

CREATE TABLE IF NOT EXISTS fw_oss_asset_upload (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '一次性上传凭证 ID',
    owner_key VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '服务端恢复的域、组织和操作者',
    purpose VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '固定业务用途编码',
    target_key VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '既有目标 ID 或空字符串',
    bucket_name VARCHAR(63) NOT NULL COMMENT '服务端选定的私有 bucket',
    object_name VARCHAR(255) NOT NULL COMMENT '服务端生成的对象名',
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '暂存状态，消费成功随业务事务移除',
    expires_at DATETIME(6) NOT NULL COMMENT '凭证到期时间，UTC',
    PRIMARY KEY (id),
    KEY idx_asset_upload_expires (expires_at, id),
    CONSTRAINT ck_asset_upload_state CHECK (state IN ('PENDING','READY'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='业务图片暂存与一次性绑定凭证；所属模块：ingot-oss-common';

INSERT INTO `member_role` (`id`, `pid`, `name`, `code`, `built_in`, `status`, `created_at`, `updated_at`, `deleted_at`) VALUES (1175083532130185217, 0, '用户角色', 'role_member_user', 1, '0', '2025-12-05 14:28:27', '2025-12-05 14:28:27', NULL);


-- Shared library schema
CREATE TABLE IF NOT EXISTS fw_file_binding (
  upload_id VARCHAR(36) PRIMARY KEY COMMENT '上传会话标识',
  payload TEXT COMMENT '协议内容',
  state VARCHAR(16) NOT NULL COMMENT '操作或凭证状态',
  ref_id VARCHAR(36) COMMENT '当前引用标识',
  expires_at BIGINT COMMENT '过期毫秒',
  file_id VARCHAR(36) COMMENT '关联文件标识',
  INDEX binding_file(file_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='来源上传凭证与取消墓碑';


-- Shared library schema
CREATE TABLE IF NOT EXISTS fw_file_nonce (
  nonce_hash CHAR(64) PRIMARY KEY COMMENT '一次性随机数摘要',
  expires_at BIGINT NOT NULL COMMENT '过期毫秒',
  INDEX expiry(expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='来源委托防重放记录';


-- Shared library schema
CREATE TABLE IF NOT EXISTS fw_file_operation (
  request_id VARCHAR(36) NOT NULL COMMENT '原始业务操作号',
  actor_key VARCHAR(480) NOT NULL COMMENT '在线主体键',
  actor_hash CHAR(64) NOT NULL COMMENT '主体键摘要',
  intent_digest CHAR(64) NOT NULL COMMENT '规范化业务意图的带密钥摘要',
  PRIMARY KEY(actor_hash,request_id),
  state VARCHAR(16) NOT NULL COMMENT '操作或凭证状态',
  lease_version BIGINT NOT NULL COMMENT '租约代次',
  lease_until BIGINT NOT NULL COMMENT '租约到期毫秒',
  result_id VARCHAR(100) COMMENT '结果业务标识',
  result_version VARCHAR(64) COMMENT '结果业务版本',
  changed_at BIGINT NOT NULL COMMENT '最后变更毫秒',
  INDEX leases(state,lease_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='来源业务操作与执行租约';


-- Shared library schema
CREATE TABLE IF NOT EXISTS fw_file_outbox (
  event_id VARCHAR(36) PRIMARY KEY COMMENT '事件标识',
  payload TEXT NOT NULL COMMENT '协议内容',
  attempts INT NOT NULL COMMENT '投递次数',
  next_attempt BIGINT NOT NULL COMMENT '下次可投递毫秒',
  acknowledged BIGINT COMMENT '已确认时间毫秒',
  key_hash CHAR(64) NOT NULL COMMENT '业务字段键摘要',
  INDEX pending_key(key_hash,acknowledged),
  INDEX delivery (acknowledged, next_attempt)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='待投递的来源引用事件';


-- Shared library schema
CREATE TABLE IF NOT EXISTS fw_file_reference (
  confirmed_generation BIGINT NOT NULL DEFAULT 0 COMMENT '已获文件服务确认的代次',
  key_hash CHAR(64) PRIMARY KEY COMMENT '业务字段键摘要',
  business_key TEXT NOT NULL COMMENT '规范业务字段键',
  generation BIGINT NOT NULL COMMENT '字段引用代次',
  ref_id VARCHAR(36) UNIQUE COMMENT '当前引用标识',
  file_id VARCHAR(36) COMMENT '文件标识',
  owner_key VARCHAR(480) COMMENT '实际归属键',
  INDEX active_file(file_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='业务字段的当前引用与永久水位';


-- Shared library schema
CREATE TABLE IF NOT EXISTS fw_file_source_request (
  actor_hash CHAR(64) NOT NULL COMMENT '主体键摘要',
  request_id VARCHAR(36) NOT NULL COMMENT '原始业务操作号',
  purpose VARCHAR(100) NOT NULL COMMENT '授权用途',
  target_id VARCHAR(100) COMMENT '服务端核对的目标',
  upload_id VARCHAR(36) COMMENT '待消费上传会话',
  INDEX operation_upload(upload_id),
  PRIMARY KEY(actor_hash,request_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='来源查单的最小授权上下文';
