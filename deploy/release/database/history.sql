CREATE TABLE ingot_schema_history (
 attempt BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
 module VARCHAR(20) NOT NULL, step_id VARCHAR(120) NOT NULL, script_sha CHAR(64) NOT NULL,
 deployment VARCHAR(64) NOT NULL, plan_id VARCHAR(64) NOT NULL, authorization VARCHAR(255) NOT NULL,
 source VARCHAR(24) NOT NULL, status VARCHAR(16) NOT NULL, started_at DATETIME(6) NOT NULL,
 completed_at DATETIME(6), verification VARCHAR(100), KEY ix_module_step(module,step_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
