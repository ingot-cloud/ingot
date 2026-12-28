-- IAM 快照上单独执行，调用前设置 @cutover_utc。候选仍须经作业逐行复核。
START TRANSACTION READ ONLY;
SELECT IF(m.created_at < @cutover_utc, 'existing', 'new') AS cohort, m.status,
       CASE WHEN m.status NOT IN ('COMMITTED','ROLLED_BACK') THEN 'unresolved'
            WHEN m.auth_retain_until IS NULL THEN 'unconfirmed'
            WHEN EXISTS (SELECT 1 FROM fw_security_account_lock_state s
                         WHERE s.pending_auto_lock_id = m.id) THEN 'referenced'
            WHEN m.auth_retain_until >= UTC_TIMESTAMP(6) THEN 'protected'
            ELSE 'candidate' END AS category,
       COUNT(*) AS rows_seen, MIN(m.auth_retain_until) AS oldest_index_time,
       SUM(OCTET_LENGTH(m.id) + OCTET_LENGTH(m.request_digest) + OCTET_LENGTH(m.user_type)
           + OCTET_LENGTH(m.mutation_type) + OCTET_LENGTH(m.status)) AS text_bytes
FROM iam_security_mutation m WHERE @cutover_utc IS NOT NULL
GROUP BY cohort, m.status, category ORDER BY cohort, m.status, category;

-- 首装不依赖旧过期表。若旧表仍在，另按 password-grace 手册执行存量对账。
SELECT COUNT(*) AS legacy_table_present FROM information_schema.tables
WHERE table_schema = DATABASE() AND table_name = 'fw_security_password_expiration' AND @cutover_utc IS NOT NULL;

WITH slots AS (
    SELECT user_id, COUNT(*) AS occupied FROM fw_security_password_history GROUP BY user_id
)
SELECT IF(a.deleted_at IS NULL, 'current', 'deleted') AS account_group, COALESCE(h.occupied, 0) AS history_slots,
       COUNT(*) AS accounts, COUNT(*) - COUNT(a.password_changed_at) AS no_change_time,
       COUNT(a.password_grace_state) AS with_grace_state
FROM iam_account a LEFT JOIN slots h ON h.user_id = a.id
WHERE @cutover_utc IS NOT NULL
GROUP BY account_group, history_slots ORDER BY account_group, history_slots;
SELECT COUNT(*) AS history_without_account
FROM fw_security_password_history h LEFT JOIN iam_account a ON a.id = h.user_id
WHERE a.id IS NULL AND @cutover_utc IS NOT NULL;
COMMIT;
