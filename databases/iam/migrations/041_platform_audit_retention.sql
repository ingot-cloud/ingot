-- 升级时暂停旧节点写入。回填条件与旧版自授权排除和最早授权人查询一致。可重跑，不覆盖已有证据。
CREATE TABLE IF NOT EXISTS iam_assignment_provenance (
    assignment_id BIGINT UNSIGNED NOT NULL COMMENT '平台分配标识，随分配保留',
    creator_member_id BIGINT UNSIGNED NULL COMMENT '首次创建分配的平台成员ID，历史无证据时留空',
    self_assigned BOOLEAN NOT NULL DEFAULT FALSE COMMENT '平台成员曾对自身分配执行写操作，命中后保持为真',
    PRIMARY KEY (assignment_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='平台分配来源事实，独立于日志保留期限';

CREATE TABLE IF NOT EXISTS iam_authorization_audit_archive (
    id BIGINT UNSIGNED NOT NULL COMMENT '授权与组织操作脱敏审计及投递状态记录标识',
    event_id VARCHAR(64) COLLATE utf8mb4_bin NOT NULL COMMENT '业务事件幂等标识，用于防止重复投递或重复保存',
    actor_account_id BIGINT UNSIGNED NOT NULL COMMENT '发起操作的全局账号ID',
    actor_member_id BIGINT UNSIGNED NOT NULL COMMENT '发起操作的当前域成员ID',
    domain VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '授权管理域：PLATFORM平台、TENANT租户',
    tenant_id BIGINT UNSIGNED NULL COMMENT '审计所属租户ID；平台域为空，租户域必填',
    target_type VARCHAR(64) COLLATE utf8mb4_bin NOT NULL COMMENT '审计或迁移目标的业务类型',
    target_id VARCHAR(128) COLLATE utf8mb4_bin NOT NULL COMMENT '目标业务标识，具体类型由target_type或entity_type解释',
    change_type VARCHAR(64) COLLATE utf8mb4_bin NOT NULL COMMENT '审计变更类型，对应AuditChangeType稳定字面量',
    safe_before JSON NOT NULL COMMENT '变更前脱敏摘要JSON对象，不保存凭证或敏感原值',
    safe_after JSON NOT NULL COMMENT '变更后脱敏摘要JSON对象，不保存凭证或敏感原值',
    revisions JSON NOT NULL COMMENT '本次变更涉及的对象版本JSON对象',
    delegation_id BIGINT UNSIGNED NULL COMMENT '委派标识；引用归属由本表外键及业务事务共同校验',
    assignment_id BIGINT UNSIGNED NULL COMMENT '角色分配标识；引用归属由本表外键及业务事务共同校验',
    trace_id VARCHAR(128) NULL COMMENT '请求链路追踪标识，可空',
    occurred_at DATETIME(6) NOT NULL COMMENT '业务发生时间点，UTC',
    delivered_at DATETIME(6) NULL COMMENT '审计投递完成时间点，UTC；NULL表示尚未确认投递',
    archived_at DATETIME(6) NOT NULL COMMENT '实际移入归档的时间点，UTC',
    PRIMARY KEY (id),
    UNIQUE KEY uk_iam_archive_event (event_id),
    KEY idx_iam_archive_expiry (archived_at, id),
    CONSTRAINT ck_iam_archive_platform CHECK (domain = 'PLATFORM' AND tenant_id IS NULL)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='平台操作审计归档';

INSERT INTO iam_assignment_provenance (assignment_id, creator_member_id, self_assigned)
SELECT a.id,
       (SELECT e.actor_member_id FROM iam_authorization_audit e
         WHERE e.assignment_id=a.id AND e.change_type='CREATE' AND e.domain='PLATFORM'
         ORDER BY e.occurred_at,e.id LIMIT 1),
       EXISTS (SELECT 1 FROM iam_authorization_audit e
         WHERE e.domain='PLATFORM' AND e.target_type='assignment'
           AND e.target_id=CAST(a.id AS CHAR(24)) AND e.actor_member_id=a.platform_member_id)
  FROM iam_role_assignment a
 WHERE a.domain='PLATFORM' AND a.tenant_id IS NULL
ON DUPLICATE KEY UPDATE creator_member_id=COALESCE(creator_member_id,VALUES(creator_member_id)),
                        self_assigned=self_assigned OR VALUES(self_assigned);

UPDATE iam_menu SET name='平台操作审计'
 WHERE route_name='platform.iam.authorization.audit' AND name='平台授权审计';
