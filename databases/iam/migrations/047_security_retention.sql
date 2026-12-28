-- 仅用于已安装 039 的存量库。原子扩展，历史记录全部保持未确认。
ALTER TABLE iam_security_mutation
    ADD COLUMN auth_retain_until DATETIME(6) NULL COMMENT 'UTC双方确认后允许物理回收的最早时刻，空值持续保护' AFTER deadline,
    ADD INDEX ix_mutation_confirmed (status,auth_retain_until,id);
