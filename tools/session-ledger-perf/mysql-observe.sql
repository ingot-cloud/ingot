-- Run with a read-only account. Use the candidate Auth database for the ledger sections.
SELECT JSON_OBJECT(
    'type', 'mysql_settings',
    'observedAtUtc', DATE_FORMAT(UTC_TIMESTAMP(6), '%Y-%m-%dT%H:%i:%s.%fZ'),
    'serverUuid', @@GLOBAL.server_uuid,
    'readOnly', @@GLOBAL.read_only,
    'superReadOnly', @@GLOBAL.super_read_only,
    'flushAtCommit', @@GLOBAL.innodb_flush_log_at_trx_commit,
    'syncBinlog', @@GLOBAL.sync_binlog,
    'consistency', @@GLOBAL.group_replication_consistency,
    'exitAction', @@GLOBAL.group_replication_exit_state_action,
    'singlePrimary', @@GLOBAL.group_replication_single_primary_mode,
    'timeZone', @@SESSION.time_zone
);

SELECT JSON_OBJECT(
    'type', 'gr_member',
    'memberId', MEMBER_ID,
    'role', MEMBER_ROLE,
    'state', MEMBER_STATE
)
FROM performance_schema.replication_group_members
ORDER BY MEMBER_ID;

SELECT JSON_OBJECT(
    'type', 'gr_queue',
    'certificationQueue', COUNT_TRANSACTIONS_IN_QUEUE,
    'applierQueue', COUNT_TRANSACTIONS_REMOTE_IN_APPLIER_QUEUE
)
FROM performance_schema.replication_group_member_stats
WHERE MEMBER_ID = @@GLOBAL.server_uuid;

SELECT JSON_OBJECT(
    'type', 'mysql_io',
    'readBytes', MAX(IF(VARIABLE_NAME = 'Innodb_data_read', CAST(VARIABLE_VALUE AS UNSIGNED), NULL)),
    'writtenBytes', MAX(IF(VARIABLE_NAME = 'Innodb_data_written', CAST(VARIABLE_VALUE AS UNSIGNED), NULL)),
    'fsyncs', MAX(IF(VARIABLE_NAME = 'Innodb_data_fsyncs', CAST(VARIABLE_VALUE AS UNSIGNED), NULL))
)
FROM performance_schema.global_status
WHERE VARIABLE_NAME IN ('Innodb_data_read', 'Innodb_data_written', 'Innodb_data_fsyncs');

-- Ledger sections (Auth database only).
SELECT JSON_OBJECT('type', 'ledger_control', 'mode', mode, 'schemaVersion', schema_version)
FROM auth_security_control
WHERE id = 'current';

-- Match LedgerOutboxQueue using the queue indexes.
SELECT JSON_OBJECT(
    'type', 'outbox',
    'queue', queue,
    'status', status,
    'items', COUNT(*),
    'due', SUM(CASE WHEN due_at <= observed_at THEN 1 ELSE 0 END),
    'oldestOverdueMs', MAX(CASE WHEN due_at <= observed_at
        THEN TIMESTAMPDIFF(MICROSECOND, due_at, observed_at) / 1000 END),
    'oldestAgeMs', GREATEST(0, MAX(TIMESTAMPDIFF(MICROSECOND, created_at, observed_at)) / 1000)
)
FROM (
    SELECT
        CASE
            WHEN task.id LIKE 'projection:%' THEN 'projection'
            WHEN task.root_id IS NULL AND task.operation_id IS NULL THEN 'audit'
            ELSE 'security'
        END AS queue,
        task.status,
        task.created_at,
        CASE WHEN task.status = 'RUNNING' THEN task.lease_until ELSE task.available_at END AS due_at,
        UTC_TIMESTAMP(6) AS observed_at
    FROM auth_security_outbox AS task
    JOIN auth_security_control AS ledger ON ledger.id = 'current'
        AND ledger.authority_incarnation = task.authority_incarnation
    WHERE task.status IN ('PENDING', 'RUNNING')
) AS pending
GROUP BY queue, status
ORDER BY queue, status;
