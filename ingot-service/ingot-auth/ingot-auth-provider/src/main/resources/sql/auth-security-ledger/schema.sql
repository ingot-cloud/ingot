-- Auth-owned security ledger, schema version 1.
-- Incremental only: select the Auth database explicitly. No DROP/USE/sample credentials.
-- All timestamps are UTC. Runtime checks schema, incarnation and quorum before serving.
SET SESSION time_zone = '+00:00';

CREATE TABLE IF NOT EXISTS auth_security_control (
  id varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '服务端唯一标识，不复用',
  authority_incarnation varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '不可从旧备份复用的账本实例',
  version bigint unsigned NOT NULL COMMENT '递增CAS版本',
  expires_at datetime(6) DEFAULT NULL COMMENT 'UTC截止或安全保留期限',
  payload mediumtext NOT NULL COMMENT 'AEAD密文，含格式和keyId，不含明文凭据',
  created_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC创建时间',
  updated_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC最后变更时间',
  schema_version int NOT NULL COMMENT '账本索引 schema_version，同时绑定密文AAD',
  mode varchar(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '账本索引 mode，同时绑定密文AAD',
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='安全账本执行门禁，灾难恢复必须更换实例';

CREATE TABLE IF NOT EXISTS auth_security_binding (
  id varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '服务端唯一标识，不复用',
  authority_incarnation varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '不可从旧备份复用的账本实例',
  version bigint unsigned NOT NULL COMMENT '递增CAS版本',
  expires_at datetime(6) DEFAULT NULL COMMENT 'UTC截止或安全保留期限',
  payload mediumtext NOT NULL COMMENT 'AEAD密文，含格式和keyId，不含明文凭据',
  created_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC创建时间',
  updated_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC最后变更时间',
  app_id varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 app_id，同时绑定密文AAD',
  client_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 client_id，同时绑定密文AAD',
  domain varchar(16) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 domain，同时绑定密文AAD',
  slot_epoch bigint unsigned DEFAULT NULL COMMENT '账本索引 slot_epoch，同时绑定密文AAD',
  current_context varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 current_context，同时绑定密文AAD',
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='浏览器绑定及重新登录代次';

CREATE TABLE IF NOT EXISTS auth_security_context (
  id varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '服务端唯一标识，不复用',
  authority_incarnation varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '不可从旧备份复用的账本实例',
  version bigint unsigned NOT NULL COMMENT '递增CAS版本',
  expires_at datetime(6) DEFAULT NULL COMMENT 'UTC截止或安全保留期限',
  payload mediumtext NOT NULL COMMENT 'AEAD密文，含格式和keyId，不含明文凭据',
  created_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC创建时间',
  updated_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC最后变更时间',
  app_id varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 app_id，同时绑定密文AAD',
  subject_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 subject_id，同时绑定密文AAD',
  client_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 client_id，同时绑定密文AAD',
  domain varchar(16) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 domain，同时绑定密文AAD',
  generation bigint unsigned DEFAULT NULL COMMENT '账本索引 generation，同时绑定密文AAD',
  current_sid varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 current_sid，同时绑定密文AAD',
  status varchar(32) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 status，同时绑定密文AAD',
  absolute_expires_at datetime(6) DEFAULT NULL COMMENT '账本索引 absolute_expires_at，同时绑定密文AAD',
  PRIMARY KEY (id),
  KEY ix_context_subject (subject_id,client_id,status,expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='原登录上下文与不可延长截止';

CREATE TABLE IF NOT EXISTS auth_security_session (
  id varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '服务端唯一标识，不复用',
  authority_incarnation varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '不可从旧备份复用的账本实例',
  version bigint unsigned NOT NULL COMMENT '递增CAS版本',
  expires_at datetime(6) DEFAULT NULL COMMENT 'UTC截止或安全保留期限',
  payload mediumtext NOT NULL COMMENT 'AEAD密文，含格式和keyId，不含明文凭据',
  created_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC创建时间',
  updated_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC最后变更时间',
  root_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 root_id，同时绑定密文AAD',
  subject_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 subject_id，同时绑定密文AAD',
  client_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 client_id，同时绑定密文AAD',
  tenant_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 tenant_id，同时绑定密文AAD',
  generation bigint unsigned DEFAULT NULL COMMENT '账本索引 generation，同时绑定密文AAD',
  credential_version bigint unsigned DEFAULT NULL COMMENT '账本索引 credential_version，同时绑定密文AAD',
  status varchar(32) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 status，同时绑定密文AAD',
  absolute_expires_at datetime(6) DEFAULT NULL COMMENT '账本索引 absolute_expires_at，同时绑定密文AAD',
  PRIMARY KEY (id),
  KEY ix_session_subject (subject_id,tenant_id,client_id,status,expires_at),
  KEY ix_session_root (root_id,generation,status),
  KEY ix_session_scope (tenant_id,client_id,status,expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='OAuth授权及在线身份加密快照';

CREATE TABLE IF NOT EXISTS auth_security_token (
  id varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '服务端唯一标识，不复用',
  authority_incarnation varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '不可从旧备份复用的账本实例',
  version bigint unsigned NOT NULL COMMENT '递增CAS版本',
  expires_at datetime(6) DEFAULT NULL COMMENT 'UTC截止或安全保留期限',
  payload mediumtext NOT NULL COMMENT 'AEAD密文，含格式和keyId，不含明文凭据',
  created_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC创建时间',
  updated_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC最后变更时间',
  root_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 root_id，同时绑定密文AAD',
  sid varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 sid，同时绑定密文AAD',
  family_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 family_id，同时绑定密文AAD',
  token_type varchar(32) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 token_type，同时绑定密文AAD',
  generation bigint unsigned DEFAULT NULL COMMENT '账本索引 generation，同时绑定密文AAD',
  status varchar(32) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 status，同时绑定密文AAD',
  PRIMARY KEY (id),
  KEY ix_token_sid (sid,token_type,status,expires_at),
  KEY ix_token_root (root_id,status),
  KEY ix_token_family (family_id,status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='获准AT、RT及一次性授权消费事实';

CREATE TABLE IF NOT EXISTS auth_security_operation (
  id varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '服务端唯一标识，不复用',
  authority_incarnation varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '不可从旧备份复用的账本实例',
  version bigint unsigned NOT NULL COMMENT '递增CAS版本',
  expires_at datetime(6) DEFAULT NULL COMMENT 'UTC截止或安全保留期限',
  payload mediumtext NOT NULL COMMENT 'AEAD密文，含格式和keyId，不含明文凭据',
  created_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC创建时间',
  updated_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC最后变更时间',
  root_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 root_id，同时绑定密文AAD',
  binding_digest varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 binding_digest，同时绑定密文AAD',
  client_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 client_id，同时绑定密文AAD',
  request_digest varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 request_digest，同时绑定密文AAD',
  result_sid varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 result_sid，同时绑定密文AAD',
  generation bigint unsigned DEFAULT NULL COMMENT '账本索引 generation，同时绑定密文AAD',
  lease_fence bigint unsigned DEFAULT NULL COMMENT '账本索引 lease_fence，同时绑定密文AAD',
  status varchar(32) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 status，同时绑定密文AAD',
  lease_until datetime(6) DEFAULT NULL COMMENT '账本索引 lease_until，同时绑定密文AAD',
  recovery_expires_at datetime(6) DEFAULT NULL COMMENT '账本索引 recovery_expires_at，同时绑定密文AAD',
  delivered_at datetime(6) DEFAULT NULL COMMENT '账本索引 delivered_at，同时绑定密文AAD',
  PRIMARY KEY (id),
  UNIQUE KEY uq_operation_result (result_sid),
  KEY ix_operation_binding (binding_digest,status,expires_at),
  KEY ix_operation_root (root_id,generation,status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='固定来源的幂等操作及交付结果';

CREATE TABLE IF NOT EXISTS auth_security_scope (
  id varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '服务端唯一标识，不复用',
  authority_incarnation varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '不可从旧备份复用的账本实例',
  version bigint unsigned NOT NULL COMMENT '递增CAS版本',
  expires_at datetime(6) DEFAULT NULL COMMENT 'UTC截止或安全保留期限',
  payload mediumtext NOT NULL COMMENT 'AEAD密文，含格式和keyId，不含明文凭据',
  created_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC创建时间',
  updated_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC最后变更时间',
  subject_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 subject_id，同时绑定密文AAD',
  client_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 client_id，同时绑定密文AAD',
  tenant_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 tenant_id，同时绑定密文AAD',
  scope_epoch bigint unsigned DEFAULT NULL COMMENT '账本索引 scope_epoch，同时绑定密文AAD',
  status varchar(32) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 status，同时绑定密文AAD',
  PRIMARY KEY (id),
  KEY ix_scope_subject (subject_id,tenant_id,client_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='账号租户客户端撤销代次与并发锁';

CREATE TABLE IF NOT EXISTS auth_security_outbox (
  id varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '服务端唯一标识，不复用',
  authority_incarnation varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '不可从旧备份复用的账本实例',
  version bigint unsigned NOT NULL COMMENT '递增CAS版本',
  expires_at datetime(6) DEFAULT NULL COMMENT 'UTC截止或安全保留期限',
  payload mediumtext NOT NULL COMMENT 'AEAD密文，含格式和keyId，不含明文凭据',
  created_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC创建时间',
  updated_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC最后变更时间',
  operation_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 operation_id，同时绑定密文AAD',
  root_id varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 root_id，同时绑定密文AAD',
  status varchar(32) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 status，同时绑定密文AAD',
  attempts bigint unsigned DEFAULT NULL COMMENT '账本索引 attempts，同时绑定密文AAD',
  lease_fence bigint unsigned DEFAULT NULL COMMENT '账本索引 lease_fence，同时绑定密文AAD',
  available_at datetime(6) DEFAULT NULL COMMENT '账本索引 available_at，同时绑定密文AAD',
  lease_until datetime(6) DEFAULT NULL COMMENT '账本索引 lease_until，同时绑定密文AAD',
  PRIMARY KEY (id),
  KEY ix_outbox_due (status,available_at,id),
  KEY ix_outbox_root (root_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='同事务登记的派生状态可靠任务';

CREATE TABLE IF NOT EXISTS auth_security_signing_key (
  id varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '服务端唯一标识，不复用',
  authority_incarnation varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '不可从旧备份复用的账本实例',
  version bigint unsigned NOT NULL COMMENT '递增CAS版本',
  expires_at datetime(6) DEFAULT NULL COMMENT 'UTC截止或安全保留期限',
  payload mediumtext NOT NULL COMMENT 'AEAD密文，含格式和keyId，不含明文凭据',
  created_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC创建时间',
  updated_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC最后变更时间',
  status varchar(32) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '账本索引 status，同时绑定密文AAD',
  retire_after datetime(6) DEFAULT NULL COMMENT '账本索引 retire_after，同时绑定密文AAD',
  PRIMARY KEY (id),
  KEY ix_signing_status (status,retire_after)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='持久签名密钥与轮换状态';

