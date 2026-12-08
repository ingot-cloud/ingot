-- Set @perf_client_id to the dedicated confidential test client before running.
-- Set @perf_valid_through_utc to the end of the concentrated window in UTC.
-- The output contains aggregate counts only, including for an empty pool.
WITH clock AS (
    SELECT UTC_TIMESTAMP(6) AS observed_at, CAST(@perf_valid_through_utc AS DATETIME(6)) AS requested_end
), cutoff AS (
    SELECT observed_at, CASE WHEN requested_end > observed_at THEN requested_end END AS valid_through
    FROM clock
), candidates AS (
    SELECT token.status, token.family_id, token.sid, token.root_id,
           LEAST(token.expires_at, sess.expires_at, ctx.expires_at,
                 COALESCE(sess.absolute_expires_at, sess.expires_at),
                 COALESCE(ctx.absolute_expires_at, ctx.expires_at)) AS deadline
    FROM auth_security_control AS ledger
    JOIN auth_security_session AS sess ON sess.authority_incarnation = ledger.authority_incarnation
    JOIN auth_security_context AS ctx ON ctx.authority_incarnation = ledger.authority_incarnation
        AND ctx.id = sess.root_id AND ctx.current_sid = sess.id AND ctx.generation = sess.generation
    JOIN auth_security_token AS token ON token.authority_incarnation = ledger.authority_incarnation
        AND token.sid = sess.id AND token.root_id = ctx.id
        AND token.generation = sess.generation AND token.token_type = 'refresh_token'
    WHERE ledger.id = 'current' AND ledger.mode = 'REQUIRED'
      AND sess.client_id = @perf_client_id AND ctx.client_id = @perf_client_id
      AND sess.status = 'ACTIVE' AND ctx.status = 'ACTIVE' AND ctx.app_id IS NULL
), eligible AS (
    SELECT root_id, sid, family_id
    FROM candidates CROSS JOIN cutoff
    WHERE candidates.status = 'ACTIVE' AND candidates.family_id IS NOT NULL
      AND candidates.deadline > cutoff.valid_through
)
SELECT JSON_OBJECT(
    'type', 'concentrated_refresh_pool',
    'validInputs', @perf_client_id IS NOT NULL AND LENGTH(@perf_client_id) > 0 AND valid_through IS NOT NULL,
    'mode', (SELECT mode FROM auth_security_control WHERE id = 'current'),
    'observedAtUtc', DATE_FORMAT(observed_at, '%Y-%m-%dT%H:%i:%s.%fZ'),
    'validThroughUtc', DATE_FORMAT(valid_through, '%Y-%m-%dT%H:%i:%s.%fZ'),
    'activeRefreshRows', (SELECT COUNT(*) FROM candidates WHERE status = 'ACTIVE'),
    'validRefreshRows', (SELECT COUNT(*) FROM eligible),
    'distinctContexts', (SELECT COUNT(DISTINCT root_id) FROM eligible),
    'distinctSessions', (SELECT COUNT(DISTINCT sid) FROM eligible),
    'distinctFamilies', (SELECT COUNT(DISTINCT family_id) FROM eligible),
    'consumedRefreshRows', (SELECT COUNT(*) FROM candidates WHERE status = 'CONSUMED')
)
FROM cutoff;
