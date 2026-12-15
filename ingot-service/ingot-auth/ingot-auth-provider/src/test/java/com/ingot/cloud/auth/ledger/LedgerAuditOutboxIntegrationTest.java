package com.ingot.cloud.auth.ledger;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.ingot.framework.commons.model.security.SessionRevokeReason;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * <p>真实MySQL验证审计原子登记、固定eventId重试、领取竞争和不泄露凭据。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerAuditOutboxIntegrationTest extends LedgerMysqlFixture {
    @Test void auditFactRollsBackWithSecurityTransaction() {
        assertThrows(IllegalArgumentException.class, () -> ledger.transaction(tx -> {
            enqueue(tx); throw new IllegalArgumentException("fixture rollback");
        }));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox", Long.class));
    }
    @Test void failedDeliveryRetainsSameEventIdAndSuccessAcknowledgesOriginalTask() {
        ledger.transaction(tx -> { enqueue(tx); return null; });
        String id = jdbc.queryForObject("SELECT id FROM auth_security_outbox", String.class);
        var attempts = new AtomicInteger(); var delivered = new ArrayList<String>();
        var audit = new LedgerAuditOutbox(record -> {
            delivered.add(record.getEventId()); assertNull(record.getSessionId());
            assertNull(record.getAccount());
            assertEquals(1L, record.getUserId());
            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("fixture lost reply");
        });
        var reconciler = reconciler(audit); reconciler.reconcileAudit();
        var pending = read(id); assertEquals(LedgerOutboxStatus.PENDING.getValue(), pending.fields().get(LedgerField.STATUS));
        ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.OUTBOX, id, true).orElseThrow();
            var fields = new EnumMap<LedgerField, String>(LedgerField.class); fields.putAll(row.fields()); fields.put(LedgerField.AVAILABLE_AT, tx.now().toString());
            assertTrue(tx.compareAndSet(LedgerTable.OUTBOX, row.version(), new LedgerEntry(id, row.version() + 1, null, row.payload(), fields))); return null;
        });
        reconciler.reconcileAudit(); assertEquals(List.of(id, id), delivered);
        assertEquals(LedgerOutboxStatus.DONE.getValue(), read(id).fields().get(LedgerField.STATUS));
        assertEquals(pending.payload(), read(id).payload());
    }
    @Test void secondNodeCannotClaimAnUnexpiredDeliveryLease() throws Exception {
        ledger.transaction(tx -> { enqueue(tx); return null; });
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var calls = new AtomicInteger();
        var audit = new LedgerAuditOutbox(record -> {
            calls.incrementAndGet(); entered.countDown();
            try { assertTrue(release.await(10, TimeUnit.SECONDS)); } catch (InterruptedException e) { throw new RuntimeException(e); }
        });
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(reconciler(audit)::reconcileAudit); assertTrue(entered.await(5, TimeUnit.SECONDS));
            pool.submit(reconciler(audit)::reconcileAudit).get(5, TimeUnit.SECONDS); assertEquals(1, calls.get());
            release.countDown(); first.get(5, TimeUnit.SECONDS);
        } finally { release.countDown(); }
    }
    @Test void auditBacklogCannotHideSecurityCleanupBehindItsPageLimit() {
        ledger.transaction(tx -> {
            for (int i = 0; i < 101; i++) enqueue(tx);
            assertTrue(tx.insert(LedgerTable.OUTBOX, new LedgerEntry("critical", 0, null, "absent-session", Map.of(
                    LedgerField.ROOT_ID, "fixture-root", LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue(),
                    LedgerField.ATTEMPTS, "0", LedgerField.LEASE_FENCE, "0", LedgerField.AVAILABLE_AT, tx.now().toString()))));
            return null;
        });
        reconciler(new LedgerAuditOutbox(record -> fail("security worker entered audit delivery"))).reconcile();
        assertEquals(LedgerOutboxStatus.DONE.getValue(), read("critical").fields().get(LedgerField.STATUS));
    }
    private void enqueue(JdbcSecurityLedger tx) {
        LedgerAuditOutbox.revoked(tx, OnlineToken.builder().sid("must-not-enter-audit").principalName("sensitive-account").userId(1L).tenantId(2L).clientId("client").build(), SessionRevokeReason.USER_LOGOUT, 1L);
    }
    private LedgerEntry read(String id) { return ledger.transaction(tx -> tx.read(LedgerTable.OUTBOX, id, false).orElseThrow()); }
    private LedgerReconciler reconciler(LedgerAuditOutbox audit) {
        return new LedgerReconciler(ledger, mock(LedgerAuthorizations.class), mock(LedgerBffTransactions.class),
                mock(LedgerAuthorizationCodec.class), mock(LedgerMutationFences.class), audit, mock(LedgerProjections.class));
    }
}
