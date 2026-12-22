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
