package com.ingot.cloud.auth.ledger;

import com.ingot.framework.commons.model.security.LedgerStorageMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>真实 MySQL 验证迁移、原子提交、代次竞争、持久门禁、密文完整性与 UTC 契约。</p>
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named = "LEDGER_TEST_JDBC_URL", matches = ".+/ingot_ledger_test.*")
class JdbcSecurityLedgerIntegrationTest extends LedgerMysqlFixture {
    @Test
    void inconsistentIndexKeyCannotStartAnotherAuthority() {
        byte[] encryption = new byte[32]; java.util.Arrays.fill(encryption, (byte) 1);
        byte[] differentIndex = new byte[32]; java.util.Arrays.fill(differentIndex, (byte) 3);
        var crypto = new LedgerCryptography("test", Map.of("test", java.util.Base64.getEncoder().encodeToString(encryption)), java.util.Base64.getEncoder().encodeToString(differentIndex));
        var inconsistent = new JdbcSecurityLedger(jdbc, new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource), new LedgerStorageGuard(jdbc, LedgerStorageMode.STANDALONE), crypto, INCARNATION);
        assertThrows(DataAccessException.class, () -> inconsistent.transaction(tx -> null));
        assertDoesNotThrow(() -> ledger.transaction(tx -> null));
    }
    @Test
    void additiveMigrationIsRepeatableAndPlaintextNeverPersists() {
        migrate();
        migrate();
        ledger.transaction(tx -> {
            assertTrue(tx.insert(LedgerTable.SESSION, entry("session", 0, "secret-token", Map.of(LedgerField.SUBJECT_ID, "123"))));
            return null;
        });
        String stored = jdbc.queryForObject("SELECT payload FROM auth_security_session WHERE id='session'", String.class);
        assertNotNull(stored);
        assertFalse(stored.contains("secret-token"));
        assertEquals("secret-token", store(INCARNATION, true).transaction(tx -> tx.read(LedgerTable.SESSION, "session", false).orElseThrow().payload()));
        assertEquals(9, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()", Integer.class));
    }

    @Test
    void operationSessionAndTokenCommitOrRollbackTogether() {
        assertThrows(org.springframework.dao.DataAccessException.class, () -> ledger.transaction(tx -> {
            tx.insert(LedgerTable.OPERATION, entry("op", 0, "candidate", Map.of(LedgerField.RESULT_SID, "result")));
            tx.insert(LedgerTable.SESSION, entry("result", 0, "session", Map.of()));
            tx.insert(LedgerTable.TOKEN, entry("digest", 0, "token", Map.of()));
            throw new IllegalStateException("crash before commit");
        }));
        ledger.transaction(tx -> {
            assertTrue(tx.read(LedgerTable.OPERATION, "op", false).isEmpty());
            assertTrue(tx.read(LedgerTable.SESSION, "result", false).isEmpty());
            assertTrue(tx.read(LedgerTable.TOKEN, "digest", false).isEmpty());
            return null;
        });
    }

    @Test
    void duplicateOperationOrResultCannotBeOverwritten() {
        ledger.transaction(tx -> {
            assertTrue(tx.insert(LedgerTable.OPERATION, entry("op", 0, "first", Map.of(LedgerField.RESULT_SID, "result"))));
            assertFalse(tx.insert(LedgerTable.OPERATION, entry("op", 0, "second", Map.of(LedgerField.RESULT_SID, "other"))));
            assertFalse(tx.insert(LedgerTable.OPERATION, entry("other", 0, "third", Map.of(LedgerField.RESULT_SID, "result"))));
            assertEquals("first", tx.read(LedgerTable.OPERATION, "op", false).orElseThrow().payload());
            return null;
        });
    }

    @Test
    void twoNodesCanAdvanceAnExpectedGenerationOnlyOnce() throws Exception {
        ledger.transaction(tx -> { tx.insert(LedgerTable.CONTEXT, entry("root", 0, "A", Map.of(LedgerField.GENERATION, "0"))); return null; });
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var results = new ArrayList<java.util.concurrent.Future<Boolean>>();
            for (String target : new String[]{"B", "C"}) results.add(workers.submit(() -> {
                var node = store(INCARNATION, true);
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return node.transaction(tx -> tx.compareAndSet(LedgerTable.CONTEXT, 0,
                        entry("root", 1, target, Map.of(LedgerField.GENERATION, "1"))));
            }));
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            assertNotEquals(results.getFirst().get(10, TimeUnit.SECONDS), results.getLast().get(10, TimeUnit.SECONDS));
        }
        ledger.transaction(tx -> { assertEquals(1, tx.read(LedgerTable.CONTEXT, "root", false).orElseThrow().version()); return null; });
    }

    @Test
    void staleWorkerCannotOverwriteRevocationAfterRestart() {
        ledger.transaction(tx -> { tx.insert(LedgerTable.SESSION, entry("sid", 0, "active", Map.of())); return null; });
        ledger.transaction(tx -> { assertTrue(tx.compareAndSet(LedgerTable.SESSION, 0, entry("sid", 1, "revoked", Map.of()))); return null; });
        var restarted = store(INCARNATION, true);
        restarted.transaction(tx -> {
            assertFalse(tx.compareAndSet(LedgerTable.SESSION, 0, entry("sid", 1, "late-active", Map.of())));
            assertFalse(tx.compareAndSet(LedgerTable.SESSION, 0, entry("missing", 1, "resurrect", Map.of())));
            assertFalse(tx.insert(LedgerTable.SESSION, entry("sid", 0, "recreate", Map.of())));
            assertEquals("revoked", tx.read(LedgerTable.SESSION, "sid", false).orElseThrow().payload());
            return null;
        });
    }

    @Test
    void oldIncarnationAndPrepareModeNeverAuthorize() {
        assertThrows(DataAccessException.class, () -> store("ledger-test-authority-0002", true).transaction(tx -> true));
        assertThrows(DataAccessException.class, () -> ledger.initializeEmpty());
        // 模拟不完整部署：直接改门禁不能绕过绑定索引的密文完整性。
        jdbc.update("UPDATE auth_security_control SET mode='PREPARE' WHERE id='current'");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> ledger.transaction(tx -> true));
    }

    @Test
    void fieldOrCiphertextTransplantFailsAuthentication() {
        ledger.transaction(tx -> {
            tx.insert(LedgerTable.SESSION, entry("one", 0, "credential-one", Map.of(LedgerField.SUBJECT_ID, "1")));
            tx.insert(LedgerTable.SESSION, entry("two", 0, "credential-two", Map.of(LedgerField.SUBJECT_ID, "2")));
            return null;
        });
        jdbc.update("UPDATE auth_security_session SET subject_id='2' WHERE id='one'");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> ledger.transaction(tx -> tx.read(LedgerTable.SESSION, "one", false)));
        String other = jdbc.queryForObject("SELECT payload FROM auth_security_session WHERE id='two'", String.class);
        jdbc.update("UPDATE auth_security_session SET payload=? WHERE id='one'", other);
        assertThrows(org.springframework.dao.DataAccessException.class, () -> ledger.transaction(tx -> tx.read(LedgerTable.SESSION, "one", false)));
    }

    @Test
    void utcMicrosecondDeadlineSurvivesJvmTimezonesAndCas() {
        TimeZone original = TimeZone.getDefault();
        Instant cutoff = Instant.parse("2030-01-02T03:04:05.123456Z");
        try {
            long version = 0;
            for (String zone : new String[]{"UTC", "Asia/Shanghai", "America/New_York"}) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                long expected = version++;
                ledger.transaction(tx -> {
                    var row = new LedgerEntry("time", expected, cutoff, "{}", Map.of(LedgerField.ABSOLUTE_EXPIRES_AT, cutoff.toString()));
                    if (expected == 0) assertTrue(tx.insert(LedgerTable.SESSION, row));
                    else assertTrue(tx.compareAndSet(LedgerTable.SESSION, expected - 1, row));
                    var saved = tx.read(LedgerTable.SESSION, "time", false).orElseThrow();
                    assertEquals(cutoff, saved.expiresAt());
                    assertEquals(cutoff.toString(), saved.fields().get(LedgerField.ABSOLUTE_EXPIRES_AT));
                    assertTrue(java.time.Duration.between(tx.now(), Instant.now()).abs().toSeconds() < 2);
                    return null;
                });
            }
        } finally { TimeZone.setDefault(original); }
    }

    @Test
    void clusterGuardRejectsStandaloneAndUnscopedWritesAreForbidden() {
        assertThrows(DataAccessException.class, () -> store(INCARNATION, false).transaction(tx -> true));
        assertThrows(IllegalStateException.class, () -> ledger.read(LedgerTable.SESSION, "sid", false));
        assertThrows(IllegalStateException.class, () -> ledger.insert(LedgerTable.SESSION, entry("sid", 0, "{}", Map.of())));
    }

    @Test
    void signingKeySurvivesNewNodeAndCannotBeRecreatedWhenReferencedKeyIsLost() throws Exception {
        var keys = new LedgerSigningKeys(ledger, java.time.Duration.ofDays(90), java.time.Duration.ofHours(2));
        Instant expires = Instant.now().plusSeconds(7200);
        var first = keys.forSigning(expires);
        var restarted = new LedgerSigningKeys(store(INCARNATION, true), java.time.Duration.ofDays(90), java.time.Duration.ofHours(2));
        assertEquals(first.getKeyID(), restarted.forSigning(expires).getKeyID());
        assertEquals(first.getModulus(), restarted.publicKeys().getKeys().getFirst().toRSAKey().getModulus());
        assertFalse(restarted.publicKeys().getKeys().getFirst().isPrivate());
        String payload = jdbc.queryForObject("SELECT payload FROM auth_security_signing_key WHERE id=?", String.class, first.getKeyID());
        assertFalse(payload.contains(first.getPrivateExponent().toString()));
        jdbc.update("DELETE FROM auth_security_signing_key WHERE id=?", first.getKeyID());
        assertThrows(org.springframework.dao.DataAccessException.class, () -> restarted.forSigning(expires));
    }

    @Test
    void selectedPublicKeysReadCurrentCiphertextAndNeverReuseCorruptOrMissingRows() {
        var keys = new LedgerSigningKeys(ledger, java.time.Duration.ofDays(90), java.time.Duration.ofHours(2));
        var key = keys.forSigning(Instant.now().plusSeconds(120));
        var selected = keys.publicKeys(java.util.Set.of(key.getKeyID())).getKeys();
        assertEquals(1, selected.size());
        assertFalse(selected.getFirst().isPrivate());
        assertTrue(keys.publicKeys(java.util.Set.of("unknown-key")).getKeys().isEmpty());
        jdbc.update("UPDATE auth_security_signing_key SET payload=? WHERE id=?", "corrupt", key.getKeyID());
        assertThrows(org.springframework.dao.DataAccessException.class, () -> keys.publicKeys(java.util.Set.of(key.getKeyID())));
        jdbc.update("DELETE FROM auth_security_signing_key WHERE id=?", key.getKeyID());
        assertTrue(keys.publicKeys(java.util.Set.of(key.getKeyID())).getKeys().isEmpty());
    }

    @Test
    void rotatingSigningKeyRetainsPublicKeyUntilActualTokenDeadline() throws Exception {
        var keys = new LedgerSigningKeys(ledger, java.time.Duration.ofMillis(1), java.time.Duration.ZERO);
        Instant expires = Instant.now().plusSeconds(7200);
        var first = keys.forSigning(expires);
        var second = keys.forSigning(expires);
        assertNotEquals(first.getKeyID(), second.getKeyID());
        assertTrue(keys.publicKeys().getKeys().stream().anyMatch(key -> key.getKeyID().equals(first.getKeyID())));
        ledger.transaction(tx -> {
            var retained = tx.read(LedgerTable.SIGNING_KEY, first.getKeyID(), false).orElseThrow();
            assertTrue(Instant.parse(retained.fields().get(LedgerField.RETIRE_AFTER)).isAfter(expires));
            return null;
        });
    }

    private LedgerEntry entry(String id, long version, String payload, Map<LedgerField, String> fields) {
        return new LedgerEntry(id, version, Instant.parse("2030-01-02T03:04:05Z"), payload, fields);
    }
}
