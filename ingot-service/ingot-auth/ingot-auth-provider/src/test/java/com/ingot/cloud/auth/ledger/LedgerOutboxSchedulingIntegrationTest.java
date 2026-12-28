package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import com.ingot.cloud.auth.config.SecurityLedgerConfiguration;
import com.ingot.framework.commons.model.security.SecurityMutationResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <p>在独立的真实 MySQL 库验证通道提交、时钟、补扫及同库多消费者的空闲开销。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerOutboxSchedulingIntegrationTest extends LedgerMysqlFixture {
    @org.junit.jupiter.api.BeforeEach
    void selectClaimMode() {
        if (clusterMode()) ledger = store(INCARNATION, true, true);
    }

    private boolean clusterMode() {
        return Boolean.parseBoolean(System.getenv("LEDGER_TEST_SCHEDULING_CLUSTER"));
    }

    @Test void onlyCommittedPendingWritesSignalTheirLane() {
        var signals = ledger.outboxSignals;
        signals.enable(true);
        assertThrows(IllegalArgumentException.class, () -> ledger.transaction(tx -> {
            insert(tx, "rolled-back", Instant.now());
            throw new IllegalArgumentException("rollback");
        }));
        assertFalse(poll(signals, LedgerOutboxQueue.SECURITY));
        ledger.transaction(tx -> {
            insert(tx, "one", Instant.now());
            insert(tx, "two", Instant.now());
            assertFalse(poll(signals, LedgerOutboxQueue.SECURITY));
            return null;
        });
        assertTrue(poll(signals, LedgerOutboxQueue.SECURITY));
        assertFalse(poll(signals, LedgerOutboxQueue.SECURITY));
        assertFalse(poll(signals, LedgerOutboxQueue.AUDIT));
    }

    @Test void auditAndProjectionSignalsAreIndependentAndOnlySuccessfulRequeueWakes() {
        var signals = ledger.outboxSignals;
        signals.enable(true);
        ledger.transaction(tx -> {
            Map<LedgerField, String> audit = Map.of(LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue(),
                    LedgerField.LEASE_FENCE, "0", LedgerField.ATTEMPTS, "0", LedgerField.AVAILABLE_AT, tx.now().toString());
            tx.insert(LedgerTable.OUTBOX, new LedgerEntry("audit", 0, null, "audit-fixture", audit));
            LedgerProjections.enqueue(tx, "root", "sid");
            return null;
        });
        assertTrue(poll(signals, LedgerOutboxQueue.AUDIT));
        assertTrue(poll(signals, LedgerOutboxQueue.PROJECTION));
        assertFalse(poll(signals, LedgerOutboxQueue.SECURITY));
        ledger.transaction(tx -> {
            var old = tx.read(LedgerTable.OUTBOX, "audit", true).orElseThrow();
            assertTrue(tx.compareAndSet(LedgerTable.OUTBOX, 0,
                    new LedgerEntry(old.id(), 1, null, old.payload(), old.fields())));
            return null;
        });
        assertTrue(poll(signals, LedgerOutboxQueue.AUDIT));
        ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.OUTBOX, "audit", true).orElseThrow();
            assertFalse(tx.compareAndSet(LedgerTable.OUTBOX, 0, row));
            return null;
        });
        assertFalse(poll(signals, LedgerOutboxQueue.AUDIT));
    }

    @Test void deadlineIsScopedToQueueAndLeaseAndBoundedByHorizon() {
        long horizon = 60_000;
        ledger.transaction(tx -> {
            Instant now = tx.now();
            insert(tx, "late", now.plusSeconds(20));
            insert(tx, "lease", now);
            var row = tx.read(LedgerTable.OUTBOX, "lease", true).orElseThrow();
            var fields = new EnumMap<>(row.fields());
            fields.put(LedgerField.STATUS, LedgerOutboxStatus.RUNNING.getValue());
            fields.put(LedgerField.LEASE_UNTIL, now.plusSeconds(10).toString());
            assertTrue(tx.compareAndSet(LedgerTable.OUTBOX, 0, new LedgerEntry(row.id(), 1, null, row.payload(), fields)));
            long delay = tx.nextOutboxDelayMillis(LedgerOutboxQueue.SECURITY, horizon);
            assertTrue(delay > 5_000 && delay <= 10_000, "lease deadline: " + delay);
            assertEquals(horizon, tx.nextOutboxDelayMillis(LedgerOutboxQueue.AUDIT, horizon));
            return null;
        });
    }

    @Test void newlyCommittedWorkPreemptsFutureTimerAndRemoteWorkSurvivesMissedSignal() throws Exception {
        JdbcSecurityLedger other = store(INCARNATION, true);
        var registry = new SimpleMeterRegistry();
        try (var scheduler = new LedgerOutboxScheduler(ledger, reconciler(ledger), registry)) {
            ledger.transaction(tx -> { insert(tx, "future", tx.now().plusSeconds(120)); return null; });
            scheduler.afterSingletonsInstantiated();
            await(() -> registry.find("ingot.auth.outbox.scans").tag("queue", "SECURITY").counter() != null, 3_000);
            ledger.transaction(tx -> { insert(tx, "local", tx.now()); return null; });
            await(() -> done("local"), 1_000);
            other.transaction(tx -> { insert(tx, "remote", tx.now()); return null; });
            await(() -> done("remote"), LedgerOutboxScheduler.SECURITY_SCAN_MILLIS + 1_000);
            assertFalse(done("future"));
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void skippedExpiredLeaseIsRecheckedOnceWithoutSpinning(boolean holdThroughRetry) throws Exception {
        var consumer = store(INCARNATION, true, true);
        var meters = new SimpleMeterRegistry();
        var misses = meters.counter("ingot.auth.outbox.unclaimed.scans", "queue", "SECURITY");
        String id = "locked-expired";
        ledger.transaction(tx -> {
            var past = tx.now().minusSeconds(5);
            var fields = Map.of(LedgerField.ROOT_ID, "fixture", LedgerField.STATUS, LedgerOutboxStatus.RUNNING.getValue(),
                    LedgerField.LEASE_UNTIL, past.toString(), LedgerField.ATTEMPTS, "1",
                    LedgerField.LEASE_FENCE, "1", LedgerField.AVAILABLE_AT, past.minusSeconds(30).toString());
            assertTrue(tx.insert(LedgerTable.OUTBOX, new LedgerEntry(id, 0, null, "absent-session", fields)));
            return null;
        });
        try (var scheduler = new LedgerOutboxScheduler(consumer, reconciler(consumer), meters);
             var holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (var lock = holder.prepareStatement("SELECT id FROM auth_security_outbox WHERE id=? FOR UPDATE")) {
                lock.setString(1, id);
                try (var row = lock.executeQuery()) { assertTrue(row.next()); }
                scheduler.afterSingletonsInstantiated();
                await(() -> misses.count() >= 1, 3_000);
                if (holdThroughRetry) {
                    await(() -> misses.count() >= 2, 800);
                    // 第二次仍被占用时回到常规补扫间隔，持续冲突不能变成紧循环。
                    Thread.sleep(300);
                    assertEquals(2, misses.count());
                }
            } finally {
                holder.rollback();
            }
            long released = System.nanoTime();
            await(() -> done(id), 3_000);
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - released);
            System.out.printf("outbox-lock heldThroughRetry=%s afterReleaseMs=%d misses=%.0f%n",
                    holdThroughRetry, millis, misses.count());
            if (!holdThroughRetry) assertTrue(millis < 800, "短暂行锁不应再等整秒");
            assertEquals(2, jdbc.queryForObject("SELECT attempts FROM auth_security_outbox WHERE id=?", Integer.class, id));
            assertEquals(2, jdbc.queryForObject("SELECT lease_fence FROM auth_security_outbox WHERE id=?", Integer.class, id));
        }
    }

    @Test
    void firstScanFailureAfterIdleDoesNotInheritTheIdleDelay() throws Exception {
        var registry = new SimpleMeterRegistry();
        var consumer = org.mockito.Mockito.spy(reconciler(ledger));
        org.mockito.Mockito.doThrow(new org.springframework.jdbc.CannotGetJdbcConnectionException(
                        "test connection unavailable", new java.sql.SQLTransientConnectionException("test", "08001")))
                .doCallRealMethod().when(consumer).processDue(org.mockito.Mockito.eq(LedgerOutboxQueue.SECURITY),
                        org.mockito.Mockito.any());
        var scans = registry.counter("ingot.auth.outbox.scans", "queue", "SECURITY");
        var errors = registry.counter("ingot.auth.outbox.scan.errors", "queue", "SECURITY");
        try (var scheduler = new LedgerOutboxScheduler(ledger, consumer, registry)) {
            scheduler.afterSingletonsInstantiated();
            // 等待空闲间隔升至 4 秒以上。故障发生在取走提交信号之后，恢复必须靠重新检查持久任务。
            await(() -> scans.count() >= 3, 6_000);
            ledger.transaction(tx -> { insert(tx, "idle-recovery", tx.now()); return null; });
            await(() -> errors.count() == 1, 2_000);
            await(() -> done("idle-recovery"), 2_500);
            assertEquals(1, jdbc.queryForObject("SELECT attempts FROM auth_security_outbox WHERE id='idle-recovery'",
                    Integer.class));
        }
    }

    @Test
    void repeatedScanFailuresBackOffEvenWhenAnotherCommitSignals() throws Exception {
        var meters = new SimpleMeterRegistry();
        var errors = meters.counter("ingot.auth.outbox.scan.errors", "queue", "SECURITY");
        var consumer = org.mockito.Mockito.spy(reconciler(ledger));
        var secondFailure = new AtomicLong();
        var retry = new AtomicLong();
        org.mockito.Mockito.doThrow(new org.springframework.dao.DataAccessResourceFailureException("first"))
                .doAnswer(call -> {
                    secondFailure.set(System.nanoTime());
                    throw new org.springframework.dao.DataAccessResourceFailureException("second");
                }).doAnswer(call -> {
                    retry.compareAndSet(0, System.nanoTime());
                    return call.callRealMethod();
                }).when(consumer).processDue(org.mockito.Mockito.eq(LedgerOutboxQueue.SECURITY), org.mockito.Mockito.any());
        try (var scheduler = new LedgerOutboxScheduler(ledger, consumer, meters)) {
            scheduler.afterSingletonsInstantiated();
            ledger.transaction(tx -> { insert(tx, "first", tx.now()); return null; });
            await(() -> errors.count() == 2, 4_000);
            ledger.transaction(tx -> { insert(tx, "second", tx.now()); return null; });
            await(() -> retry.get() != 0, 4_000);
            assertTrue(retry.get() - secondFailure.get() >= TimeUnit.SECONDS.toNanos(2));
            await(() -> done("first") && done("second"), 3_000);
            assertEquals(2, errors.count());
        }
    }

    /** 只加载 Spring 定时任务基础设施，并给回退路径提供具名线程。 */
    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class SchedulingConfiguration { }

    @Test void springSelectsOneSchedulingPathAndDrainsExistingWorkAfterRollback() throws Exception {
        for (boolean adaptive : new boolean[]{true, false}) {
            String id = "before-restart-" + adaptive;
            ledger.transaction(tx -> { insert(tx, id, tx.now()); return null; });
            try (var context = new AnnotationConfigApplicationContext()) {
                context.register(SchedulingConfiguration.class);
                context.registerBean(SimpleMeterRegistry.class);
                for (String name : new String[]{"taskScheduler", LedgerReconciler.AUDIT_SCHEDULER, LedgerReconciler.PROJECTION_SCHEDULER})
                    context.registerBean(name, java.util.concurrent.ScheduledExecutorService.class, () -> Executors.newSingleThreadScheduledExecutor());
                var properties = new LedgerProperties();
                properties.setAdaptiveOutbox(adaptive);
                context.registerBean(LedgerOutboxSchedule.class, () -> new SecurityLedgerConfiguration().ledgerOutboxSchedule(
                        ledger, reconciler(ledger), properties, context.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class)));
                context.refresh();
                assertEquals(1, context.getBeansOfType(LedgerOutboxSchedule.class).size());
                assertEquals(adaptive ? 0 : 3, context.getBean(ScheduledTaskHolder.class).getScheduledTasks().size());
                await(() -> done(id), 3_000);
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LEDGER_TEST_OUTBOX_BENCHMARK", matches = "true")
    void measureCommitToIdentityProcessing() throws Exception {
        try (var pool = pool(8)) {
            var store = store(INCARNATION, true, clusterMode(), pool);
            measureImmediateTasks(store, new JdbcTemplate(pool));
            System.out.printf("outbox-connections created=%d peak=%d%n", pool.getCreateCount(), pool.getActivePeak());
        }
    }

    private void measureImmediateTasks(JdbcSecurityLedger store, JdbcTemplate verification) throws Exception {
        var started = new ArrayBlockingQueue<Long>(1);
        var mutations = mock(LedgerMutationFences.class);
        // P4 把远端查询和持锁完成拆开。采样仍截止于首次进入远端查询，同时核验所有任务已提交 DONE。
        var terminal = mock(SecurityMutationResult.class);
        when(terminal.terminal()).thenReturn(true);
        when(mutations.fetch(anyString())).thenAnswer(call -> {
            assertTrue(started.offer(System.nanoTime()));
            return terminal;
        });
        var reconciler = new LedgerReconciler(store, null, null, null, mutations, null, null);
        long[] latencies = new long[1000];
        var registry = new SimpleMeterRegistry();
        try (var scheduler = new LedgerOutboxScheduler(store, reconciler, registry)) {
            scheduler.afterSingletonsInstantiated();
            for (int i = 0; i < latencies.length; i++) {
                String id = "mutation-" + i;
                var committed = new AtomicLong();
                store.transaction(tx -> {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override public void afterCommit() { committed.set(System.nanoTime()); }
                    });
                    assertTrue(tx.insert(LedgerTable.OUTBOX, new LedgerEntry(id, 0, null, LedgerMutationFences.TASK_PREFIX + id,
                            Map.of(LedgerField.OPERATION_ID, id, LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue(),
                                    LedgerField.ATTEMPTS, "0", LedgerField.LEASE_FENCE, "0", LedgerField.AVAILABLE_AT, tx.now().toString()))));
                    return null;
                });
                Long seen = started.poll(5, TimeUnit.SECONDS);
                assertNotNull(seen);
                latencies[i] = Math.max(0, seen - committed.get());
            }
            await(() -> verification.queryForObject("SELECT COUNT(*) FROM auth_security_outbox "
                    + "WHERE status='DONE' AND attempts=1", Integer.class) == latencies.length, 5_000);
        }
        Arrays.sort(latencies);
        long p99 = TimeUnit.NANOSECONDS.toMillis(latencies[989]);
        System.out.printf("outbox-immediate samples=%d p99=%dms%n", latencies.length, p99);
        assertTrue(p99 <= 1000);
    }

    @ParameterizedTest
    @Execution(ExecutionMode.CONCURRENT)
    @CsvSource({"1,false", "1,true", "3,false", "3,true"})
    @EnabledIfEnvironmentVariable(named = "LEDGER_TEST_OUTBOX_BENCHMARK", matches = "true")
    void compareIdleSqlWithSameNumberOfConsumers(int nodes, boolean future) throws Exception {
        if (future) ledger.transaction(tx -> { insert(tx, "future", tx.now().plusSeconds(1800)); return null; });
        var original = new ArrayList<AutoCloseable>();
        var adaptive = new ArrayList<AutoCloseable>();
        var registry = new SimpleMeterRegistry();
        try {
            for (int i = 0; i < nodes; i++) {
                var fixed = new LedgerOutboxSchedule.Fixed(reconciler(store(INCARNATION, true)));
                var executor = Executors.newScheduledThreadPool(3);
                original.add(executor::shutdownNow);
                for (Runnable poll : java.util.List.<Runnable>of(fixed::security, fixed::audit, fixed::projection))
                    executor.scheduleWithFixedDelay(poll, 0, 1, TimeUnit.SECONDS);
            }
            long before = measureIdle(3);
            for (var fixed : original) fixed.close();
            original.clear();
            for (int i = 0; i < nodes; i++) {
                var store = store(INCARNATION, true, clusterMode());
                var scheduler = new LedgerOutboxScheduler(store, reconciler(store), registry);
                adaptive.add(scheduler);
                scheduler.afterSingletonsInstantiated();
            }
            long after = measureIdle(35);
            System.out.printf("outbox-idle nodes=%d future=%b window=65s fixed=%d adaptive=%d%n", nodes, future, before, after);
            assertTrue(before > 0 && after > 0 && after <= before * 0.2);
        } finally {
            for (var fixed : original) fixed.close();
            for (var scheduler : adaptive) scheduler.close();
        }
    }

    private long measureIdle(int warmupSeconds) throws InterruptedException {
        TimeUnit.SECONDS.sleep(warmupSeconds);
        long lost = digestLoss();
        long start = idleStatements();
        TimeUnit.SECONDS.sleep(65);
        long count = idleStatements() - start;
        assertEquals(lost, digestLoss(), "MySQL statement digest samples were lost; repeat with a larger digest table");
        return count;
    }

    private long digestLoss() {
        return admin.queryForObject("SELECT VARIABLE_VALUE FROM performance_schema.global_status WHERE VARIABLE_NAME = 'Performance_schema_digest_lost'", Long.class);
    }

    private long idleStatements() {
        return admin.queryForObject("""
                SELECT COALESCE(SUM(COUNT_STAR), 0) FROM performance_schema.events_statements_summary_by_digest
                WHERE SCHEMA_NAME = ? AND (LOWER(DIGEST_TEXT) LIKE '%auth_security_control%'
                    OR LOWER(DIGEST_TEXT) LIKE '%auth_security_outbox%' OR LOWER(DIGEST_TEXT) LIKE '%innodb_flush_log_at_trx_commit%'
                    OR LOWER(DIGEST_TEXT) LIKE 'set session%time_zone%')
                """, Long.class, database);
    }

    private boolean poll(LedgerOutboxSignals signals, LedgerOutboxQueue queue) {
        try { return signals.await(queue, 0); }
        catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
    }

    private void insert(JdbcSecurityLedger tx, String id, Instant due) {
        assertTrue(tx.insert(LedgerTable.OUTBOX, new LedgerEntry(id, 0, null, "absent-session", Map.of(
                LedgerField.ROOT_ID, "fixture", LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue(),
                LedgerField.ATTEMPTS, "0", LedgerField.LEASE_FENCE, "0", LedgerField.AVAILABLE_AT, due.toString()))));
    }

    private LedgerReconciler reconciler(JdbcSecurityLedger store) {
        // 所有夹具都指向不存在的 session，任何投递或撤销调用都应使测试失败。
        return new LedgerReconciler(store, null, null, null, null, null, null);
    }

    private boolean done(String id) {
        return jdbc.queryForObject("SELECT status FROM auth_security_outbox WHERE id=?", String.class, id)
                .equals(LedgerOutboxStatus.DONE.getValue());
    }

    private void await(BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "outbox condition timed out");
            Thread.sleep(10);
        }
    }
}
