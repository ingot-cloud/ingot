package com.ingot.cloud.auth.ledger;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import com.ingot.framework.commons.model.security.LedgerStorageMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>双节点签发、紧急吊销和多批换写使用同一独立 MySQL 实例。</p>
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named = "LEDGER_TEST_JDBC_URL", matches = ".+/ingot_ledger_test.*")
class LedgerLifecycleIntegrationTest extends LedgerMysqlFixture {
    private LedgerSigningKeys node(JdbcSecurityLedger storage) {
        return new LedgerSigningKeys(storage, Duration.ofDays(1), Duration.ofMinutes(1));
    }

    @Test
    void simultaneousManualRotationAndRevocation() throws Exception {
        var first = node(ledger);
        var second = node(store(INCARNATION, true));
        Instant expires = Instant.now().plusSeconds(3600);
        String old = first.forSigning(expires).getKeyID();
        String target = UUID.randomUUID().toString();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(() -> first.rotate(old, target));
            var right = pool.submit(() -> second.rotate(old, target));
            assertEquals(target, left.get());
            assertEquals(target, right.get());
        }
        assertEquals(target, first.forSigning(expires).getKeyID());
        assertEquals(2, second.publicKeys().size());
        assertThrows(RuntimeException.class, () -> first.rotate(old, UUID.randomUUID().toString()));
        second.revoke(old);
        first.revoke(old);
        assertTrue(first.publicKeys(Set.of(old)).isEmpty());
        first.revoke(target);
        assertTrue(second.publicKeys().isEmpty());
        assertNotEquals(target, second.forSigning(expires).getKeyID());
        assertEquals(1, first.publicKeys().size());
    }

    @Test
    void scheduledAndManualRotationShareOneFenceAtExpiry() throws Exception {
        var original = new LedgerSigningKeys(ledger, Duration.ofMillis(1), Duration.ZERO);
        var expiry = Instant.now().plusSeconds(300);
        String previous = original.forSigning(expiry).getKeyID();
        var manual = node(ledger);
        var expiryWorker = node(store(INCARNATION, true));
        String target = UUID.randomUUID().toString();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var automatic = pool.submit(() -> expiryWorker.forSigning(expiry).getKeyID());
            var explicit = pool.submit(() -> {
                try { return manual.rotate(previous, target); }
                catch (org.springframework.dao.DataAccessException stale) { return null; }
            });
            String selected = automatic.get();
            String requested = explicit.get();
            assertNotEquals(previous, selected);
            if (requested != null) assertEquals(requested, selected);
            assertEquals(selected, manual.forSigning(expiry).getKeyID());
            assertEquals(2, manual.publicKeys().size());
        }
    }

    private String key(int number) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) number);
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Test
    void distinctIdentifiersCannotAliasTheSameMaterial() {
        assertThrows(IllegalArgumentException.class, () -> new LedgerCryptography("next",
                Map.of("test", key(1), "next", key(1)), key(2)));
    }

    private JdbcSecurityLedger next() {
        var crypto = new LedgerCryptography("next", Map.of("test", key(1), "next", key(3)), key(2));
        return new JdbcSecurityLedger(jdbc, new DataSourceTransactionManager(dataSource),
                new LedgerStorageGuard(jdbc, LedgerStorageMode.STANDALONE), crypto, INCARNATION);
    }

    @Test
    void migrationSurvivesRestartAndPreservesConcurrentState() throws Exception {
        var kid = node(ledger).forSigning(Instant.now().plusSeconds(60)).getKeyID();
        ledger.transaction(tx -> {
            for (String id : new String[]{"one", "two", "three"})
                assertTrue(tx.insert(LedgerTable.OPERATION, new LedgerEntry(id, 0, Instant.parse("2031-01-01T00:00:00Z"),
                        "pending", Map.of(LedgerField.RESULT_SID, id))));
            return null;
        });
        var table = LedgerTable.OPERATION;
        var writer = next();
        assertThrows(IllegalArgumentException.class, () -> writer.rewrap(table, 2, 1));
        assertEquals(1, writer.rewrap(table, 1, 1).changed());
        assertEquals(Map.of("1:test", 2L, "1:next", 1L), writer.references(table));
        var restarted = next();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var batch = pool.submit(() -> restarted.rewrap(table, 2, 2));
            var business = pool.submit(() -> writer.transaction(tx -> {
                var row = tx.read(table, "two", true).orElseThrow();
                return tx.compareAndSet(table, row.version(), new LedgerEntry(row.id(), 1, row.expiresAt(), "done", row.fields()));
            }));
            assertTrue(business.get());
            assertEquals(0, batch.get().invalid());
        }
        for (var item : LedgerTable.values()) {
            assertEquals(0, restarted.rewrap(item, 10, 10).invalid());
            assertEquals(0, restarted.rewrap(item, 10, 10).changed());
            assertFalse(restarted.references(item).containsKey("1:test"));
        }
        assertEquals("done", restarted.transaction(tx -> tx.read(table, "two", false).orElseThrow().payload()));
        assertEquals(kid, node(restarted).forSigning(Instant.now().plusSeconds(60)).getKeyID());
        assertThrows(RuntimeException.class, () -> ledger.transaction(tx -> tx.read(table, "one", false)));
    }

    @Test
    void corruptCiphertextCannotCountTowardsRetirement() {
        node(ledger).forSigning(Instant.now().plusSeconds(60));
        jdbc.update("UPDATE auth_security_signing_key SET payload = '1:test:bad:tag'");
        var result = next().rewrap(LedgerTable.SIGNING_KEY, 1, 1);
        assertEquals(1, result.invalid());
        assertEquals(0, result.changed());
        assertEquals(Map.of("1:test", 1L), next().references(LedgerTable.SIGNING_KEY));
    }
}
