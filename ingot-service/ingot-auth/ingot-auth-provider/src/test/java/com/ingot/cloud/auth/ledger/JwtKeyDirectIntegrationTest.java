package com.ingot.cloud.auth.ledger;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import com.ingot.cloud.auth.ledger.JwtKeyOperations.Command;
import com.ingot.framework.authorization.SdkAuthorizationException;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.utils.SecretPolicy;
import com.ingot.framework.security.core.InSecurityProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 普通部署的直接换钥走真实加密账本，每项用例使用独立临时库。 */
class JwtKeyDirectIntegrationTest extends LedgerMysqlFixture {
    private final Instant deadline = Instant.now().plusSeconds(3600);
    private final AuthorizationContext actor = new AuthorizationContext(AuthorizationDomain.PLATFORM, null, "account", "member");
    private final InSecurityProperties security = new InSecurityProperties();
    private LedgerSigningKeys keys;
    private JwtKeyOperations ops;
    private String old;

    @BeforeEach void setupKeys() {
        var properties = new LedgerProperties();
        properties.setIncarnation(INCARNATION);
        keys = spy(new LedgerSigningKeys(ledger, Duration.ofDays(1), Duration.ofHours(2), Duration.ofDays(1),
                new SigningKeyHints(INCARNATION, null)));
        old = keys.forSigning(deadline).getKeyID();
        ops = new JwtKeyOperations(ledger, keys, properties, security);
    }

    private Command direct(String status, String confirmation) {
        return new Command(UUID.randomUUID().toString(), old, "incident review", confirmation, "DIRECT", status);
    }

    @Test void rotationWithOneKeyIsAtomicAndIdempotent() throws Exception {
        var inventory = ops.inventory();
        assertEquals(1, inventory.keys().size());
        assertFalse(inventory.managed());
        assertEquals(JwtKeyMode.DIRECT, inventory.mode());
        var cmd = direct("SIGNING", "确认轮换");
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> ops.submit("rotate", cmd, actor, "local"));
            var two = pool.submit(() -> ops.submit("rotate", cmd, actor, "local"));
            var op = one.get();
            assertEquals(op, two.get());
            assertEquals("APPLIED", op.status());
            assertEquals(JwtKeyMode.DIRECT, op.mode());
            assertEquals(op.targetKid(), keys.forSigning(deadline).getKeyID());
            assertNotEquals(old, op.targetKid());
            assertEquals(2, keys.publicKeys().size());
            assertEquals(1, ops.inventory().operations().size());
            String id = JwtKeyJournal.PREFIX + cmd.requestId();
            var audit = ledger.transaction(tx -> JwtKeyJournal.audit(tx.read(LedgerTable.OPERATION, id, false).orElseThrow()));
            assertEquals("account", audit.account());
            assertEquals("member", audit.member());
            assertEquals("local", audit.address());
            assertEquals(cmd.reason(), audit.reason());
            assertNotNull(audit.finishedAt());
            assertFalse(jdbc.queryForObject("SELECT payload FROM auth_security_operation WHERE id=?", String.class, id)
                    .contains(cmd.reason()));
            var changed = new Command(cmd.requestId(), old, "different", "确认轮换", "DIRECT", "SIGNING");
            assertThrows(SdkAuthorizationException.class, () -> ops.submit("rotate", changed, actor, "local"));
            assertThrows(SdkAuthorizationException.class, () -> ops.submit("revoke", direct("SIGNING", "确认吊销"), actor, "local"));
            var history = ops.submit("revoke", direct("VERIFY", "确认吊销"), actor, "local");
            assertEquals("APPLIED", history.status());
            assertNull(history.targetKid());
            assertEquals(op.targetKid(), keys.forSigning(deadline).getKeyID());
            assertTrue(keys.publicKeys(Set.of(old)).isEmpty());
        }
    }

    @Test void singleKeyEmergencyDisablesOldKeyAndCreatesFreshKey() {
        var original = keys.select(deadline);
        var cmd = direct("SIGNING", "确认吊销");
        var op = ops.submit("revoke", cmd, actor, "local");
        assertEquals("APPLIED", op.status());
        assertFalse(original.available());
        assertTrue(keys.publicKeys(Set.of(old)).isEmpty());
        assertNotEquals(old, op.targetKid());
        assertEquals(op.targetKid(), keys.forSigning(deadline).getKeyID());
        assertEquals(op, ops.submit("revoke", cmd, actor, "local"));
        assertEquals(2, ops.inventory().keys().size());
    }

    @Test void interruptedEmergencyStaysRevokedUntilNextSigningCompletesOriginalOperation() {
        keys.prepare();
        String standby = jdbc.queryForObject("SELECT id FROM auth_security_signing_key WHERE status='PREPARED'", String.class);
        doThrow(new IllegalStateException()).when(keys).ensureReplacement();
        var op = ops.submit("revoke", direct("SIGNING", "确认吊销"), actor, "local");
        assertEquals("REPLACING", op.status());
        assertTrue(keys.publicKeys().isEmpty());
        ledger.transaction(tx -> {
            String id = JwtKeyJournal.PREFIX + op.requestId();
            var entry = tx.read(LedgerTable.OPERATION, id, true).orElseThrow();
            assertTrue(tx.compareAndSet(LedgerTable.OPERATION, entry.version(), new LedgerEntry(id,
                    entry.version() + 1, tx.now().minus(Duration.ofDays(40)), entry.payload(), entry.fields())));
            return null;
        });
        new LedgerRetention(ledger).clean();
        assertEquals("REPLACING", ops.lookup(op.requestId()).status());
        String current = keys.forSigning(deadline).getKeyID();
        assertFalse(Set.of(old, standby).contains(current));
        var recovered = ops.lookup(op.requestId());
        assertEquals("APPLIED", recovered.status());
        assertEquals(current, recovered.targetKid());
    }

    @Test void guardRejectsStaleModesMissingConfirmationAndDisabledDirectOperations() {
        var cmd = direct("SIGNING", "确认轮换");
        assertThrows(SdkAuthorizationException.class, () -> ops.submit("rotate", direct("SIGNING", null), actor, "local"));
        assertThrows(SdkAuthorizationException.class, () -> ops.submit("rotate", direct(null, "确认轮换"), actor, "local"));
        assertThrows(SdkAuthorizationException.class, () -> ops.submit("revoke", cmd, actor, "local"));
        security.getJwk().setRequireApproval(true);
        assertEquals(JwtKeyMode.READ_ONLY, ops.inventory().mode());
        assertThrows(SdkAuthorizationException.class, () -> ops.submit("rotate", cmd, actor, "local"));
        security.getJwk().setRequireApproval(false);
        try (var policy = mockStatic(SecretPolicy.class, CALLS_REAL_METHODS)) {
            policy.when(SecretPolicy::managed).thenReturn(true);
            assertEquals(JwtKeyMode.APPROVAL, ops.inventory().mode());
            assertThrows(SdkAuthorizationException.class, () -> ops.submit("rotate", cmd, actor, "local"));
        }
        assertTrue(ops.inventory().operations().isEmpty());
        assertEquals(old, keys.forSigning(deadline).getKeyID());
    }

    @Test void legacyOperationWithoutModeRemainsApprovalOnly() {
        var row = new LedgerEntry("legacy", 0, deadline, """
                {"operation":{"action":"rotate","kid":"old","status":"PENDING"}}
                """, java.util.Map.of());
        assertEquals(JwtKeyMode.APPROVAL, JwtKeyJournal.audit(row).operation().mode());
    }

    @Test void failedAuditRollsBackKeyChange() {
        jdbc.execute("CREATE TRIGGER reject_jwt BEFORE INSERT ON auth_security_operation FOR EACH ROW "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='unavailable'");
        assertThrows(DataAccessException.class, () -> ops.submit("rotate", direct("SIGNING", "确认轮换"), actor, "local"));
        assertThrows(DataAccessException.class, () -> ops.submit("revoke", direct("SIGNING", "确认吊销"), actor, "local"));
        assertEquals(old, keys.forSigning(deadline).getKeyID());
        assertEquals(1, ops.inventory().keys().size());
    }
}
