package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证 MySQL 当前读、通道隔离、轮转、公平性及启用新旧路径的部署顺序。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerClusterClaimsIntegrationTest extends LedgerMysqlFixture {
    @Test void skipsLockedRowsAndAlternatesReadyAndExpiredWithoutOverClaiming() throws Exception {
        var clustered = store(INCARNATION, true, true);
        var queue = LedgerOutboxQueue.SECURITY;
        var claims = new LedgerClusterClaims();
        ledger.transaction(tx -> {
            Instant now = tx.now();
            for (int i = 0; i < 4; i++) {
                insert(tx, "a" + i, now, false);
                insert(tx, "b" + i, now, true);
            }
            insert(tx, "future", now.plusSeconds(90), false);
            insert(tx, "owned", now.plusSeconds(90), true);
            return null;
        });
        var locked = new CountDownLatch(1);
        var unlock = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var holder = threads.submit(() -> ledger.transaction(tx -> {
                tx.read(LedgerTable.OUTBOX, "a0", true).orElseThrow();
                locked.countDown();
                try { assertTrue(unlock.await(4, TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                return null;
            }));
            try {
                assertTrue(locked.await(2, TimeUnit.SECONDS));
                var ids = new ConcurrentSkipListSet<String>();
                assertEquals(2, claims.process(clustered, queue, () -> true, row -> ids.add(row.id())));
                assertEquals(Set.of("a1", "a2"), ids);
                ids.clear();
                assertEquals(2, claims.process(clustered, queue, () -> true, row -> ids.add(row.id())));
                assertEquals(Set.of("b0", "b1"), ids);
            } finally { unlock.countDown(); holder.get(); }
        }
        var mixed = new LedgerReconciler(ledger, null, null, null, null, null, null);
        mixed.reconcile();
        assertEquals(4, count("status='DONE'"));
        assertEquals(4, count("status='RUNNING' AND attempts=1"));
        assertEquals(1, count("id='owned' AND attempts=0"));
        assertEquals(1, count("id='future' AND status='PENDING'"));
    }

    @Test void corruptHeadRemainsAndEveryHealthyRowProgresses() {
        var clustered = store(INCARNATION, true, true);
        ledger.transaction(tx -> {
            Instant now = tx.now();
            for (int i = 0; i < 9; i++) insert(tx, "row-" + i, now, false);
            return null;
        });
        jdbc.update("UPDATE auth_security_outbox SET payload='bad-envelope' WHERE id < 'row-6'");
        var worker = new LedgerReconciler(clustered, null, null, null, null, null, null);
        for (int i = 0; i < 12; i++) worker.processDue(LedgerOutboxQueue.SECURITY, () -> true);
        assertEquals(3, count("status='DONE' AND attempts=1"));
        assertEquals(6, count("status='PENDING' AND version=0"));
    }

    @Test void upgradesLegacyRowsAndKeepsOldWriterAndReaderCompatible() {
        jdbc.execute("ALTER TABLE auth_security_outbox DROP INDEX ix_outbox_done_channel, DROP INDEX ix_outbox_channel_due, DROP INDEX ix_outbox_channel_lease");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> store(INCARNATION, true, true));
        jdbc.execute("ALTER TABLE auth_security_outbox DROP COLUMN outbox_channel");
        ledger.transaction(tx -> { insert(tx, "old", tx.now(), false); return null; });
        for (String resource : List.of("outbox-channel.sql", "outbox-channel-indexes.sql"))
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                    new org.springframework.core.io.ClassPathResource("sql/auth-security-ledger/" + resource)).execute(dataSource);
        var clustered = store(INCARNATION, true, true);
        new LedgerReconciler(clustered, null, null, null, null, null, null).reconcile();
        assertEquals(1, count("status='DONE' AND id='old'"));
        clustered.transaction(tx -> { insert(tx, "new", tx.now(), false); return null; });
        new LedgerReconciler(ledger, null, null, null, null, null, null).reconcile();
        assertEquals(2, count("status='DONE' AND outbox_channel='SECURITY'"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LEDGER_TEST_OUTBOX_BENCHMARK", matches = "true")
    void compareThreeConsumersUnderBacklog() throws Exception {
        int tasks = 600;
        CountDownLatch start;
        long lost = lost();
        for (boolean clustered : List.of(false, true)) {
            ledger.transaction(tx -> {
                Instant now = tx.now();
                for (int i = 0; i < tasks; i++) insert(tx, clustered + "-" + i, now, i % 2 == 0);
                return null;
            });
            start = new CountDownLatch(1);
            var ready = start;
            var complete = new java.util.concurrent.atomic.AtomicInteger();
            long statements = statements();
            long begin = System.nanoTime();
            // 两条领取路径使用相同的连接预算。先等待三个消费者退出，再释放连接池。
            try (var pool = pool(8); var threads = Executors.newFixedThreadPool(3)) {
                var runs = new ArrayList<Future<?>>();
                for (int i = 0; i < 3; i++) {
                    var worker = new LedgerReconciler(store(INCARNATION, true, clustered, pool),
                            null, null, null, null, null, null);
                    runs.add(threads.submit(() -> {
                        ready.await();
                        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
                        while (complete.get() < tasks) {
                            assertTrue(System.nanoTime() < until, "backlog stopped progressing");
                            complete.addAndGet(worker.processDue(LedgerOutboxQueue.SECURITY, () -> true));
                        }
                        return null;
                    }));
                }
                start.countDown();
                for (var run : runs) run.get(120, TimeUnit.SECONDS);
                System.out.printf("backlog-connections clustered=%b created=%d peak=%d%n", clustered,
                        pool.getCreateCount(), pool.getActivePeak());
            }
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
            long sql = statements() - statements;
            assertEquals(tasks, complete.get());
            assertEquals(tasks, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox WHERE status='DONE' AND attempts=1 AND id LIKE ?",
                    Integer.class, clustered + "-%"));
            assertEquals(lost, lost());
            System.out.printf("outbox-backlog clustered=%s tasks=%d statements=%d elapsedMs=%d%n", clustered, tasks, sql, elapsed);
        }
    }

    private int count(String condition) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox WHERE " + condition, Integer.class);
    }

    private long lost() {
        return admin.queryForObject("SELECT VARIABLE_VALUE FROM performance_schema.global_status WHERE VARIABLE_NAME='Performance_schema_digest_lost'", Long.class);
    }

    private long statements() {
        return admin.queryForObject("""
                SELECT COALESCE(SUM(COUNT_STAR),0) FROM performance_schema.events_statements_summary_by_digest
                WHERE SCHEMA_NAME=? AND (LOWER(DIGEST_TEXT) LIKE '%auth_security_%' OR LOWER(DIGEST_TEXT) LIKE '%innodb_flush_log_at_trx_commit%'
                    OR LOWER(DIGEST_TEXT) LIKE 'set session%time_zone%' OR LOWER(DIGEST_TEXT) LIKE 'select utc_timestamp%')
                """, Long.class, database);
    }

    private void insert(JdbcSecurityLedger tx, String id, Instant due, boolean leased) {
        var fields = new EnumMap<LedgerField, String>(LedgerField.class);
        fields.put(LedgerField.ROOT_ID, "root");
        fields.put(LedgerField.STATUS, (leased ? LedgerOutboxStatus.RUNNING : LedgerOutboxStatus.PENDING).getValue());
        fields.put(LedgerField.LEASE_FENCE, "0");
        fields.put(LedgerField.ATTEMPTS, "0");
        fields.put(LedgerField.AVAILABLE_AT, due.toString());
        if (leased) fields.put(LedgerField.LEASE_UNTIL, due.toString());
        assertTrue(tx.insert(LedgerTable.OUTBOX, new LedgerEntry(id, 0, null, "missing-session", fields)));
    }
}
