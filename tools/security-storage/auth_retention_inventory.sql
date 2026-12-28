-- 在批准的只读快照单独执行，调用前设置 @cutover_utc 和 @current_incarnation。
-- 整表分组仅用于一次性核数，不能替代应用层解密、锁定、引用和回执验证。
SET SESSION time_zone = '+00:00';
SET SESSION information_schema_stats_expiry = 0;
START TRANSACTION READ ONLY;
SELECT family, current_instance, cohort, category, COUNT(*) AS rows_seen,
       COALESCE(SUM(bytes),0) AS payload_bytes, MIN(deadline) AS oldest_index_time
FROM (
    SELECT 'binding' AS family, authority_incarnation = @current_incarnation AS current_instance,
           IF(created_at < @cutover_utc, 'existing', 'new') AS cohort,
           IF(expires_at IS NULL, 'no_deadline', IF(expires_at < UTC_TIMESTAMP(6), 'expired', 'unexpired')) AS category,
           OCTET_LENGTH(payload) AS bytes, expires_at AS deadline
    FROM auth_security_binding
    UNION ALL
    SELECT 'context' AS family, authority_incarnation = @current_incarnation AS current_instance,
           IF(created_at < @cutover_utc, 'existing', 'new') AS cohort,
           IF(expires_at IS NULL, 'no_deadline', IF(expires_at < UTC_TIMESTAMP(6), 'expired', 'unexpired')) AS category,
           OCTET_LENGTH(payload) AS bytes, expires_at AS deadline
    FROM auth_security_context
    UNION ALL
    SELECT 'session' AS family, authority_incarnation = @current_incarnation AS current_instance,
           IF(created_at < @cutover_utc, 'existing', 'new') AS cohort,
           IF(expires_at IS NULL, 'no_deadline', IF(expires_at < UTC_TIMESTAMP(6), 'expired', 'unexpired')) AS category,
           OCTET_LENGTH(payload) AS bytes, expires_at AS deadline
    FROM auth_security_session
    UNION ALL
    SELECT 'token' AS family, authority_incarnation = @current_incarnation AS current_instance,
           IF(created_at < @cutover_utc, 'existing', 'new') AS cohort,
           IF(expires_at IS NULL, 'no_deadline', IF(expires_at < UTC_TIMESTAMP(6), 'expired', 'unexpired')) AS category,
           OCTET_LENGTH(payload) AS bytes, expires_at AS deadline
    FROM auth_security_token
    UNION ALL
    SELECT 'operation' AS family, authority_incarnation = @current_incarnation AS current_instance,
           IF(created_at < @cutover_utc, 'existing', 'new') AS cohort,
           CASE WHEN status IN ('COMMITTED','ROLLED_BACK') THEN
                     CASE WHEN expires_at IS NOT NULL THEN 'receipt_to_verify'
                          WHEN lease_until IS NOT NULL THEN 'ready_to_verify' ELSE 'history' END
                WHEN expires_at IS NULL THEN 'no_deadline' ELSE COALESCE(status,'unknown') END AS category,
           OCTET_LENGTH(payload) AS bytes, expires_at AS deadline
    FROM auth_security_operation
    UNION ALL
    SELECT 'outbox' AS family, authority_incarnation = @current_incarnation AS current_instance,
           IF(created_at < @cutover_utc, 'existing', 'new') AS cohort,
           CONCAT(outbox_channel, '/', COALESCE(status, 'unknown')) AS category,
           OCTET_LENGTH(payload) AS bytes, updated_at AS deadline
    FROM auth_security_outbox
    UNION ALL
    SELECT 'signing_key' AS family, authority_incarnation = @current_incarnation AS current_instance,
           IF(created_at < @cutover_utc, 'existing', 'new') AS cohort,
           IF(retire_after IS NULL, 'no_deadline', COALESCE(status, 'unknown')) AS category,
           OCTET_LENGTH(payload) AS bytes, retire_after AS deadline
    FROM auth_security_signing_key
) AS inventory
WHERE @cutover_utc IS NOT NULL AND @current_incarnation IS NOT NULL
GROUP BY family, current_instance, cohort, category
ORDER BY family, current_instance, cohort, category;

-- 补充等待浏览器的过期意图与恢复截止分布。仅统计索引，不推断未发证、载荷版本或是否已擦除。
SELECT authority_incarnation = @current_incarnation AS current_instance,
       IF(created_at < @cutover_utc, 'existing', 'new') AS cohort,
       CASE WHEN status = 'COMPLETED' THEN
                CASE WHEN recovery_expires_at IS NULL THEN 'missing_recovery_deadline'
                     WHEN recovery_expires_at <= UTC_TIMESTAMP(6) THEN 'recovery_due'
                     ELSE 'recoverable_window' END
            WHEN result_sid IS NOT NULL THEN 'expired_with_result_index'
            WHEN status IN ('LOGIN', 'SELECT_TENANT') THEN 'expired_waiting_browser'
            ELSE 'expired_in_flight' END AS operation_group,
       COUNT(*) AS rows_seen, COALESCE(SUM(OCTET_LENGTH(payload)), 0) AS payload_bytes
FROM auth_security_operation
WHERE @cutover_utc IS NOT NULL AND @current_incarnation IS NOT NULL
  AND (status = 'COMPLETED' OR (expires_at < UTC_TIMESTAMP(6)
       AND status IN ('LOGIN', 'SELECT_TENANT', 'AUTHENTICATING', 'COMMITTING', 'UNKNOWN')))
GROUP BY current_instance, cohort, operation_group
ORDER BY current_instance, cohort, operation_group;

-- 每表的完整物理行数包括旧实例。昨日新增只统计仍在库的行，不能推断当天已回收量。
-- 客户端按签发时间，签名密钥按退役时间，任务按可用、租约或完成索引，其余按 expires_at。
WITH sizes AS (
    SELECT 'oauth2_registered_client' AS family, COUNT(*) AS physical_rows, COUNT(*) - COUNT(client_secret_expires_at) AS missing_time,
           COUNT(CASE WHEN client_id_issued_at >= UTC_DATE() - INTERVAL 1 DAY AND client_id_issued_at < UTC_DATE() THEN 1 END) AS added_yesterday
    FROM oauth2_registered_client
    UNION ALL
    SELECT 'auth_security_control' AS family, COUNT(*) AS physical_rows, COUNT(*) - COUNT(expires_at) AS missing_time,
           COUNT(CASE WHEN created_at >= UTC_DATE() - INTERVAL 1 DAY AND created_at < UTC_DATE() THEN 1 END) AS added_yesterday
    FROM auth_security_control
    UNION ALL
    SELECT 'auth_security_binding' AS family, COUNT(*) AS physical_rows, COUNT(*) - COUNT(expires_at) AS missing_time,
           COUNT(CASE WHEN created_at >= UTC_DATE() - INTERVAL 1 DAY AND created_at < UTC_DATE() THEN 1 END) AS added_yesterday
    FROM auth_security_binding
    UNION ALL
    SELECT 'auth_security_context' AS family, COUNT(*) AS physical_rows, COUNT(*) - COUNT(expires_at) AS missing_time,
           COUNT(CASE WHEN created_at >= UTC_DATE() - INTERVAL 1 DAY AND created_at < UTC_DATE() THEN 1 END) AS added_yesterday
    FROM auth_security_context
    UNION ALL
    SELECT 'auth_security_operation' AS family, COUNT(*) AS physical_rows, COUNT(*) - COUNT(expires_at) AS missing_time,
           COUNT(CASE WHEN created_at >= UTC_DATE() - INTERVAL 1 DAY AND created_at < UTC_DATE() THEN 1 END) AS added_yesterday
    FROM auth_security_operation
    UNION ALL
    SELECT 'auth_security_outbox' AS family, COUNT(*) AS physical_rows, COUNT(*) - COUNT(CASE status WHEN 'PENDING' THEN available_at WHEN 'RUNNING' THEN lease_until WHEN 'DONE' THEN updated_at END) AS missing_time,
           COUNT(CASE WHEN created_at >= UTC_DATE() - INTERVAL 1 DAY AND created_at < UTC_DATE() THEN 1 END) AS added_yesterday
    FROM auth_security_outbox
    UNION ALL
    SELECT 'auth_security_scope' AS family, COUNT(*) AS physical_rows, COUNT(*) - COUNT(expires_at) AS missing_time,
           COUNT(CASE WHEN created_at >= UTC_DATE() - INTERVAL 1 DAY AND created_at < UTC_DATE() THEN 1 END) AS added_yesterday
    FROM auth_security_scope
    UNION ALL
    SELECT 'auth_security_session' AS family, COUNT(*) AS physical_rows, COUNT(*) - COUNT(expires_at) AS missing_time,
           COUNT(CASE WHEN created_at >= UTC_DATE() - INTERVAL 1 DAY AND created_at < UTC_DATE() THEN 1 END) AS added_yesterday
    FROM auth_security_session
    UNION ALL
    SELECT 'auth_security_signing_key' AS family, COUNT(*) AS physical_rows, COUNT(*) - COUNT(retire_after) AS missing_time,
           COUNT(CASE WHEN created_at >= UTC_DATE() - INTERVAL 1 DAY AND created_at < UTC_DATE() THEN 1 END) AS added_yesterday
    FROM auth_security_signing_key
    UNION ALL
    SELECT 'auth_security_token' AS family, COUNT(*) AS physical_rows, COUNT(*) - COUNT(expires_at) AS missing_time,
           COUNT(CASE WHEN created_at >= UTC_DATE() - INTERVAL 1 DAY AND created_at < UTC_DATE() THEN 1 END) AS added_yesterday
    FROM auth_security_token
)
SELECT family, physical_rows, missing_time, ROUND(missing_time / NULLIF(physical_rows, 0), 6) AS missing_fraction,
       added_yesterday, t.data_length AS data_bytes, t.index_length AS index_bytes
FROM sizes JOIN information_schema.tables t ON t.table_schema = DATABASE() AND t.table_name = family
WHERE @cutover_utc IS NOT NULL AND @current_incarnation IS NOT NULL
ORDER BY family;

-- 操作按已索引状态分组。无需暴露账号、请求、会话标识或密文。
SELECT authority_incarnation = @current_incarnation AS current_instance, COALESCE(status, 'unknown') AS operation_status,
       COUNT(*) AS rows_seen, COUNT(*) - COUNT(expires_at) AS missing_deadline, MIN(created_at) AS oldest_creation
FROM auth_security_operation
WHERE @cutover_utc IS NOT NULL AND @current_incarnation IS NOT NULL
GROUP BY current_instance, operation_status ORDER BY current_instance, operation_status;

-- 只统计真正已到期的等待与过租任务。无截止和未来重试不计作积压。
WITH backlog AS (
    SELECT authority_incarnation = @current_incarnation AS current_instance, outbox_channel, status,
           CASE status WHEN 'PENDING' THEN available_at WHEN 'RUNNING' THEN lease_until END AS due_at
    FROM auth_security_outbox
    WHERE @cutover_utc IS NOT NULL AND @current_incarnation IS NOT NULL AND status IN ('PENDING', 'RUNNING')
)
SELECT current_instance, outbox_channel, status, COUNT(*) AS unfinished, COUNT(*) - COUNT(due_at) AS missing_time,
       COUNT(CASE WHEN due_at <= UTC_TIMESTAMP(6) THEN 1 END) AS overdue,
       MIN(CASE WHEN due_at <= UTC_TIMESTAMP(6) THEN due_at END) AS oldest_due_utc
FROM backlog
GROUP BY current_instance, outbox_channel, status ORDER BY current_instance, outbox_channel, status;
COMMIT;
