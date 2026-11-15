package com.ingot.cloud.auth.ledger;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>真实MySQL验证保留边界、活跃引用、永久撤销栅栏及未确认任务不会被回收。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerRetentionIntegrationTest extends LedgerMysqlFixture {
    @Test
    void expiredCiphertextsAreBoundedButLiveReferencesAndPermanentFencesRemain() {
        Instant old = Instant.now().minus(Duration.ofDays(40));
        Instant recent = Instant.now().minus(Duration.ofDays(10));
        Instant future = Instant.now().plusSeconds(600);
        insert(LedgerTable.CONTEXT, "live-root", future, Map.of(LedgerField.STATUS, LedgerLifecycle.ACTIVE.getValue()));
        insert(LedgerTable.CONTEXT, "old-root", old, Map.of(LedgerField.STATUS, LedgerLifecycle.REVOKED.getValue()));
        insert(LedgerTable.SESSION, "live-session", future, Map.of(LedgerField.ROOT_ID, "live-root"));
        insert(LedgerTable.SESSION, "old-session", old, Map.of(LedgerField.ROOT_ID, "old-root"));
        insert(LedgerTable.TOKEN, "old-token", old, Map.of(LedgerField.ROOT_ID, "old-root", LedgerField.SID, "old-session"));
        insert(LedgerTable.TOKEN, "recent-token", recent, Map.of());
        insert(LedgerTable.TOKEN, "old-consumed-live-family", old, Map.of(LedgerField.ROOT_ID, "live-root"));
        insert(LedgerTable.OPERATION, "live-result-op", old, Map.of(LedgerField.RESULT_SID, "live-session"));
        insert(LedgerTable.OPERATION, "old-op", old, Map.of(LedgerField.RESULT_SID, "old-session"));
        insert(LedgerTable.OPERATION, "undecided-mutation", null, Map.of());
        insert(LedgerTable.SCOPE, "permanent-epoch", old, Map.of(LedgerField.SCOPE_EPOCH, "9", LedgerField.STATUS, LedgerScopeStatus.BLOCKED.getValue()));
        new LedgerRetention(ledger).clean();
        assertMissing(LedgerTable.TOKEN, "old-token"); assertMissing(LedgerTable.SESSION, "old-session");
        assertMissing(LedgerTable.OPERATION, "old-op"); assertMissing(LedgerTable.CONTEXT, "old-root");
        assertPresent(LedgerTable.CONTEXT, "live-root"); assertPresent(LedgerTable.SESSION, "live-session");
        assertPresent(LedgerTable.TOKEN, "recent-token"); assertPresent(LedgerTable.TOKEN, "old-consumed-live-family");
        assertPresent(LedgerTable.OPERATION, "live-result-op"); assertPresent(LedgerTable.OPERATION, "undecided-mutation");
        assertPresent(LedgerTable.SCOPE, "permanent-epoch"); assertPresent(LedgerTable.CONTROL, JdbcSecurityLedger.CONTROL_ID);
        assertThrows(IllegalArgumentException.class, () -> ledger.transaction(tx -> tx.purgeRetained(LedgerTable.SCOPE, old, 1)));
    }

    @Test
    void unfinishedAuditAndCleanupTasksRemainEvenAfterLongRetention() {
        Instant old = Instant.now().minus(Duration.ofDays(400));
        insert(LedgerTable.OUTBOX, "pending-audit", null, Map.of(LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue()));
        insert(LedgerTable.OUTBOX, "running-cleanup", null, Map.of(LedgerField.STATUS, LedgerOutboxStatus.RUNNING.getValue()));
        insert(LedgerTable.OUTBOX, "delivered-task", null, Map.of(LedgerField.STATUS, LedgerOutboxStatus.DONE.getValue()));
        jdbc.update("UPDATE auth_security_outbox SET updated_at = ?", LocalDateTime.ofInstant(old, ZoneOffset.UTC));
        new LedgerRetention(ledger).clean();
        assertPresent(LedgerTable.OUTBOX, "pending-audit"); assertPresent(LedgerTable.OUTBOX, "running-cleanup");
        assertMissing(LedgerTable.OUTBOX, "delivered-task");
    }

    @Test
    void signingKeysRetainCurrentPointerAndActualVerificationDeadline() {
        Instant old = Instant.now().minus(Duration.ofDays(40));
        insert(LedgerTable.SIGNING_KEY, "old-key", old, Map.of(LedgerField.STATUS, LedgerKeyStatus.VERIFY.getValue(), LedgerField.RETIRE_AFTER, old.toString()));
        insert(LedgerTable.SIGNING_KEY, "still-needed", old, Map.of(LedgerField.STATUS, LedgerKeyStatus.VERIFY.getValue(), LedgerField.RETIRE_AFTER, Instant.now().plusSeconds(600).toString()));
        insert(LedgerTable.SIGNING_KEY, "referenced-key", old, Map.of(LedgerField.STATUS, LedgerKeyStatus.VERIFY.getValue(), LedgerField.RETIRE_AFTER, old.toString()));
        ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.CONTROL, JdbcSecurityLedger.CONTROL_ID, true).orElseThrow();
            try {
                var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                var payload = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(row.payload()); payload.put(LedgerSigningKeys.POINTER, "referenced-key");
                assertTrue(tx.compareAndSet(LedgerTable.CONTROL, row.version(), new LedgerEntry(row.id(), row.version() + 1, row.expiresAt(), mapper.writeValueAsString(payload), row.fields())));
            } catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
            return null;
        });
        new LedgerRetention(ledger).clean();
        assertMissing(LedgerTable.SIGNING_KEY, "old-key"); assertPresent(LedgerTable.SIGNING_KEY, "still-needed"); assertPresent(LedgerTable.SIGNING_KEY, "referenced-key");
    }

    @Test
    void batchLimitAndAeadValidationPreventUnboundedOrUnverifiedDeletion() {
        Instant old = Instant.now().minus(Duration.ofDays(40));
        insert(LedgerTable.TOKEN, "one", old, Map.of()); insert(LedgerTable.TOKEN, "two", old, Map.of());
        int removed = ledger.transaction(tx -> tx.purgeRetained(LedgerTable.TOKEN, tx.now().minus(Duration.ofDays(30)), 1));
        assertEquals(1, removed);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_token", Integer.class));
        jdbc.update("UPDATE auth_security_token SET payload = 'corrupted' WHERE id IN ('one','two')");
        assertThrows(RuntimeException.class, () -> ledger.transaction(tx -> tx.purgeRetained(LedgerTable.TOKEN, tx.now().minus(Duration.ofDays(30)), 1)));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_token", Integer.class));
        assertEquals(7, jdbc.queryForObject("SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.statistics WHERE table_schema=DATABASE() AND INDEX_NAME LIKE '%retention'", Integer.class));
    }

    private void insert(LedgerTable table, String id, Instant expiry, Map<LedgerField, String> fields) {
        ledger.transaction(tx -> { assertTrue(tx.insert(table, new LedgerEntry(id, 0, expiry, "{}", fields))); return null; });
    }
    private void assertPresent(LedgerTable table, String id) { boolean exists = ledger.transaction(tx -> tx.read(table, id, false).isPresent()); assertTrue(exists); }
    private void assertMissing(LedgerTable table, String id) { boolean absent = ledger.transaction(tx -> tx.read(table, id, false).isEmpty()); assertTrue(absent); }
}
