-- Offline V8 snapshot. Scans all rows. Run separately on each isolated Auth member.
-- Legacy age/root screen only. The compatible "eligible" field is an upper bound
-- for this 365-day screen. Only the ledger can validate proofs and the complete reference group.
-- Never read payloads or use this snapshot as a deletion list.
SET SESSION information_schema_stats_expiry = 0;
WITH ledger AS (
    SELECT authority_incarnation, UTC_TIMESTAMP(6) AS observed_at,
           UTC_TIMESTAMP(6) - INTERVAL 365 DAY AS cutoff,
           UTC_DATE() AS today
    FROM auth_security_control WHERE id = 'current'
), counts AS (
    SELECT COUNT(*) AS physical_rows,
           COUNT(CASE WHEN o.authority_incarnation = l.authority_incarnation THEN 1 END) AS current_rows,
           COUNT(CASE WHEN o.authority_incarnation = l.authority_incarnation
                      AND o.created_at >= l.today - INTERVAL 1 DAY AND o.created_at < l.today THEN 1 END) AS added,
           COUNT(CASE WHEN o.authority_incarnation = l.authority_incarnation
                      AND o.status = 'DONE' AND o.updated_at < l.cutoff THEN 1 END) AS past_retention,
           COUNT(CASE WHEN r.id IS NOT NULL THEN 1 END) AS protected_rows
    FROM auth_security_outbox o CROSS JOIN ledger l
    LEFT JOIN auth_security_context r
        ON o.authority_incarnation = l.authority_incarnation
        AND o.status = 'DONE' AND o.updated_at < l.cutoff
        AND r.authority_incarnation = o.authority_incarnation AND r.id = o.root_id
        AND (r.expires_at IS NULL OR r.expires_at >= l.cutoff)
)
SELECT JSON_OBJECT(
    'type', 'outbox_capacity',
    'observedAtUtc', DATE_FORMAT(l.observed_at, '%Y-%m-%dT%H:%i:%s.%fZ'),
    'physicalRows', c.physical_rows,
    'currentRows', c.current_rows,
    'addedPreviousUtcDay', c.added,
    'pastLegacyWindow', c.past_retention,
    'protectedPastRetention', c.protected_rows,
    'eligibilityScope', 'legacy-age-and-root-only',
    'eligibilityVerified', JSON_EXTRACT('false', '$'),
    'eligible', c.past_retention - c.protected_rows,
    'dataBytes', t.DATA_LENGTH,
    'indexBytes', t.INDEX_LENGTH,
    'bytesPerRow', ROUND((t.DATA_LENGTH + t.INDEX_LENGTH) / NULLIF(c.physical_rows, 0), 2)
)
FROM counts c CROSS JOIN ledger l CROSS JOIN information_schema.tables t
WHERE t.TABLE_SCHEMA = DATABASE() AND t.TABLE_NAME = 'auth_security_outbox';
