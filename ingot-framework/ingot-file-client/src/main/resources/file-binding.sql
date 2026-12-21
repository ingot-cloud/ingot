-- ingot-file-client
/*!40103 SET time_zone = '+00:00' */;
-- 来源业务库的 FC1 事务表。epoch 毫秒，使用来源的同一事务管理器。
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
CREATE TABLE IF NOT EXISTS fw_file_binding (
  upload_id VARCHAR(36) PRIMARY KEY COMMENT '上传会话标识',
  payload TEXT COMMENT '协议内容',
  state VARCHAR(16) NOT NULL COMMENT '操作或凭证状态',
  ref_id VARCHAR(36) COMMENT '当前引用标识',
  expires_at BIGINT COMMENT '过期毫秒',
  file_id VARCHAR(36) COMMENT '关联文件标识',
  INDEX binding_file(file_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='来源上传凭证与取消墓碑';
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

CREATE TABLE IF NOT EXISTS fw_file_source_request (
  actor_hash CHAR(64) NOT NULL COMMENT '主体键摘要',
  request_id VARCHAR(36) NOT NULL COMMENT '原始业务操作号',
  purpose VARCHAR(100) NOT NULL COMMENT '授权用途',
  target_id VARCHAR(100) COMMENT '服务端核对的目标',
  upload_id VARCHAR(36) COMMENT '待消费上传会话',
  INDEX operation_upload(upload_id),
  PRIMARY KEY(actor_hash,request_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='来源查单的最小授权上下文';
CREATE TABLE IF NOT EXISTS fw_file_nonce (
  nonce_hash CHAR(64) PRIMARY KEY COMMENT '一次性随机数摘要',
  expires_at BIGINT NOT NULL COMMENT '过期毫秒',
  INDEX expiry(expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='来源委托防重放记录';
