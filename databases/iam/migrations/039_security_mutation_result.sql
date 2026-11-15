-- F08-C02: IAM业务变更结果，不存密码、token、Cookie或业务载荷。
-- 增量可重入；UTC DATETIME(6)，不得以删除结果或清理Auth阻断作为回滚。
CREATE TABLE IF NOT EXISTS iam_security_mutation (
    id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '不复用的服务端操作标识',
    account_id BIGINT UNSIGNED NOT NULL COMMENT '全局账号标识',
    user_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '稳定账号域',
    tenant_id BIGINT NOT NULL COMMENT '既有正式会话撤销租户范围',
    expected_version BIGINT UNSIGNED NOT NULL COMMENT '预检业务版本',
    mutation_type VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '稳定变更类型',
    request_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '绑定操作ID和固定非敏感元数据的摘要',
    status VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '本地事务状态',
    lease_fence BIGINT UNSIGNED NOT NULL COMMENT '禁止迟到工作者写入的执行代次',
    lease_until DATETIME(6) NOT NULL COMMENT 'UTC执行租约截止',
    deadline DATETIME(6) NOT NULL COMMENT 'UTC业务执行硬截止，不能自动解除Auth阻断',
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC登记时间',
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT 'UTC最后变更时间',
    PRIMARY KEY (id),
    UNIQUE KEY uq_security_mutation_digest (request_digest),
    KEY ix_security_mutation_expiry (status,lease_until,id),
    KEY ix_security_mutation_account (account_id,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='安全变更跨库恢复的本地事务结果';
