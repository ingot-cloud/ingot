package com.ingot.cloud.auth.ledger;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties.Kind;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties.Mode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>真实MySQL验证保留边界、活跃引用、永久撤销栅栏及未确认任务不会被回收。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerRetentionIntegrationTest extends LedgerMysqlFixture {
    @Override
    protected boolean standalone() {
        return !Boolean.parseBoolean(System.getenv("LEDGER_TEST_RETENTION_GR"));
    }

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
        assertThrows(IllegalArgumentException.class, () -> ledger.transaction(tx -> tx.retentionPage(LedgerTable.SCOPE, "", old, null, 1)));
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
    void outboxBacklogDrainsInBoundedBatchesWithoutDeletingProtectedTasks() {
        var delivered = Map.of(LedgerField.STATUS, LedgerOutboxStatus.DONE.getValue());
        var old = LocalDateTime.ofInstant(Instant.now().minus(Duration.ofDays(400)), ZoneOffset.UTC);
        insert(LedgerTable.CONTEXT, "live", Instant.now().plus(Duration.ofDays(1)), Map.of());
        insert(LedgerTable.OUTBOX, "protected", null, Map.of(LedgerField.ROOT_ID, "live",
                LedgerField.STATUS, LedgerOutboxStatus.DONE.getValue()));
        insert(LedgerTable.OUTBOX, "not-delivered", null, Map.of(LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue()));
        insert(LedgerTable.OUTBOX, "leased", null, Map.of(LedgerField.STATUS, LedgerOutboxStatus.RUNNING.getValue()));
        ledger.transaction(tx -> {
            for (int i = 0; i < 225; i++) {
                assertTrue(tx.insert(LedgerTable.OUTBOX, delivered("audit-" + i, old.toInstant(ZoneOffset.UTC))));
            }
            return null;
        });
        jdbc.update("UPDATE auth_security_outbox SET updated_at = ?", old);
        var retention = new LedgerRetention(ledger);
        // 第二轮轮转到另一个通道，受保护行也占用一个扫描名额。
        for (int remaining : new int[]{125, 51, 0}) {
            retention.clean();
            assertEquals(remaining, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM auth_security_outbox WHERE id LIKE 'audit-%'", Integer.class));
            if (remaining == 125) {
                // A second cohort becomes eligible while the first one is still being drained.
                for (int i = 0; i < 25; i++) insert(LedgerTable.OUTBOX, "audit-new-" + i, null, delivered);
                jdbc.update("UPDATE auth_security_outbox SET updated_at = ? WHERE id LIKE 'audit-new-%'", old);
            }
            insert(LedgerTable.OUTBOX, "recent-" + remaining, null, delivered);
            for (String id : new String[]{"protected", "not-delivered", "leased"}) assertPresent(LedgerTable.OUTBOX, id);
        }
        retention.clean();
        assertEquals(6, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox", Integer.class));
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
        var settings = new SecurityRetentionProperties();
        settings.setBatchSize(1);
        var retention = new LedgerRetention(ledger, settings);
        retention.clean();
        assertFalse(settings.paused());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_token", Integer.class));
        jdbc.update("UPDATE auth_security_token SET payload = 'corrupted' WHERE id IN ('one','two')");
        retention.clean();
        assertTrue(settings.paused());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_token", Integer.class));
        assertEquals(7, jdbc.queryForObject("SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.statistics WHERE table_schema=DATABASE() AND INDEX_NAME LIKE '%retention'", Integer.class));
    }

    private void insert(LedgerTable table, String id, Instant expiry, Map<LedgerField, String> fields) {
        var values = new java.util.EnumMap<LedgerField, String>(LedgerField.class);
        values.putAll(fields);
        switch (table) {
            case SESSION, CONTEXT -> values.putIfAbsent(LedgerField.STATUS, "REVOKED");
            case TOKEN -> {
                values.putIfAbsent(LedgerField.TOKEN_TYPE, fields.containsKey(LedgerField.ROOT_ID) ? "access_token" : "preauth_session");
                values.putIfAbsent(LedgerField.STATUS, "REVOKED");
            }
            case OPERATION -> { if (expiry != null) values.putIfAbsent(LedgerField.STATUS, "COMPLETED"); }
            default -> { }
        }
        var row = table == LedgerTable.OUTBOX && (id.startsWith("audit-") || id.equals("delivered-task"))
                ? delivered(id, Instant.now().minus(Duration.ofDays(400))) : new LedgerEntry(id, 0, expiry, "{}", values);
        ledger.transaction(tx -> { assertTrue(tx.insert(table, row)); return null; });
    }
    private LedgerEntry delivered(String id, Instant time) {
        var done = time.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        var fields = Map.of(LedgerField.STATUS, "DONE", LedgerField.ATTEMPTS, "1",
                LedgerField.LEASE_FENCE, "1", LedgerField.AVAILABLE_AT, done.toString());
        String event = LedgerAuditOutbox.TASK_PREFIX + "{\"eventId\":\"" + id + "\"}";
        var task = new LedgerEntry(id, 0, null, event, fields);
        return new LedgerEntry(id, 0, null, LedgerDelivery.completed(task, done), fields);
    }
    private void assertPresent(LedgerTable table, String id) { boolean exists = ledger.transaction(tx -> tx.read(table, id, false).isPresent()); assertTrue(exists); }
    private void assertMissing(LedgerTable table, String id) { boolean absent = ledger.transaction(tx -> tx.read(table, id, false).isEmpty()); assertTrue(absent); }

    @Test void outstandingReservationProtectsOriginalOperationAndExpiredSession() {
        Instant old = Instant.now().minus(Duration.ofDays(400));
        insert(LedgerTable.SESSION, "candidate", old, Map.of(LedgerField.ROOT_ID, "original"));
        insert(LedgerTable.CONTEXT, "original", old, Map.of());
        insert(LedgerTable.OPERATION, "login", old, Map.of(LedgerField.RESULT_SID, "candidate"));
        insert(LedgerTable.OUTBOX, "grace:task", null, Map.of(LedgerField.STATUS, LedgerOutboxStatus.RUNNING.getValue(),
                LedgerField.ROOT_ID, "original", LedgerField.OPERATION_ID, "login"));
        new LedgerRetention(ledger).clean();
        assertPresent(LedgerTable.SESSION, "candidate");
        assertPresent(LedgerTable.CONTEXT, "original");
        assertPresent(LedgerTable.OPERATION, "login");
    }

    @ParameterizedTest
    @Tag(POOLED_SAMPLE)
    @ValueSource(ints = {100, 101, 103, 200, 500, 1000})
    void expiredGroupDrainsInBoundedClosedSlicesAcrossRestarts(int size) {
        largeChain(size);
        var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        io.micrometer.core.instrument.Metrics.addRegistry(registry);
        try {
            int left = size;
            for (int round = 0; round <= size / 100 && left > 0; round++) {
                var settings = enforce(Kind.CHAIN);
                var worker = spy(ledger);
                int deleted = new LedgerRetention(worker, settings).sweep().size();
                assertFalse(settings.paused());
                assertTrue(deleted > 0 && deleted <= 100);
                left -= deleted;
                assertEquals(left, chainRows());
                // 未清完时互相引用的上下文和会话必须一起留下。
                if (left > 0) {
                    assertPresent(LedgerTable.CONTEXT, "root");
                    assertPresent(LedgerTable.SESSION, "sid");
                }
                verify(worker, atMost(50)).retentionLinks(any(), any(), anyList(), any(), anyInt());
                if (round == 0 && size > 100) {
                    var family = LedgerTable.TOKEN.getValue();
                    assertEquals(1, registry.counter("ingot.security.retention.rows",
                            "family", family, "outcome", "oversize_groups").count());
                    assertTrue(registry.get("ingot.security.retention.oversize.age.seconds")
                            .tag("family", family).summary().max() >= Duration.ofDays(399).toSeconds());
                }
            }
            assertEquals(0, left);
            assertTrue(new LedgerRetention(ledger).sweep().isEmpty());
        } finally {
            io.micrometer.core.instrument.Metrics.removeRegistry(registry);
            registry.close();
        }
    }

    private void largeChain(int size) {
        var old = Instant.now().minus(Duration.ofDays(400));
        insert(LedgerTable.CONTEXT, "root", old, Map.of(LedgerField.CURRENT_SID, "sid"));
        insert(LedgerTable.SESSION, "sid", old, Map.of(LedgerField.ROOT_ID, "root"));
        for (int i = 0; i < size - 2; i += 100) {
            int offset = i;
            ledger.transaction(tx -> {
                for (int j = offset; j < Math.min(offset + 100, size - 2); j++) {
                    assertTrue(tx.insert(LedgerTable.TOKEN, new LedgerEntry("token-" + j, 0, old, "{}", Map.of(
                            LedgerField.ROOT_ID, "root", LedgerField.SID, "sid", LedgerField.FAMILY_ID, "sid",
                            LedgerField.TOKEN_TYPE, "access_token", LedgerField.STATUS, "REVOKED"))));
                }
                return null;
            });
        }
    }

    private int chainRows() {
        return jdbc.queryForObject("SELECT (SELECT COUNT(*) FROM auth_security_token) + "
                + "(SELECT COUNT(*) FROM auth_security_session) + (SELECT COUNT(*) FROM auth_security_context)", Integer.class);
    }

    @Test
    @Tag(POOLED_SAMPLE)
    void latePageLiveOrPendingChildPreventsAnySlice() {
        largeChain(200);
        var links = Map.of(LedgerField.ROOT_ID, "root", LedgerField.SID, "sid", LedgerField.TOKEN_TYPE, "access_token");
        insert(LedgerTable.TOKEN, "zzz", Instant.now().plusSeconds(500), links);
        var retention = new LedgerRetention(ledger);
        retention.clean();
        assertEquals(201, chainRows());
        ledger.transaction(tx -> {
            var fields = new HashMap<>(links);
            fields.put(LedgerField.STATUS, "PENDING");
            assertTrue(tx.compareAndSet(LedgerTable.TOKEN, 0, new LedgerEntry("zzz", 1,
                    Instant.now().minus(Duration.ofDays(400)), "{}", fields)));
            return null;
        });
        retention.clean();
        assertEquals(201, chainRows());
    }

    @Test
    @Tag(POOLED_SAMPLE)
    void lockedParentIsNeverSkippedAndTwoWorkersDrainWithoutDoubleDelete() throws Exception {
        largeChain(500);
        var settings = enforce(Kind.CHAIN);
        var one = new LedgerRetention(ledger, settings);
        try (var secondSource = pool(8);
                var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var two = new LedgerRetention(store(INCARNATION, standalone(), false, secondSource), settings);
            ledger.transaction(tx -> {
                tx.read(LedgerTable.CONTEXT, "root", true).orElseThrow();
                try { pool.submit(one::clean).get(4, java.util.concurrent.TimeUnit.SECONDS); }
                catch (Exception failure) { throw new AssertionError(failure); }
                assertEquals(500, chainRows());
                return null;
            });
            assertFalse(settings.paused());
            int left = 500;
            for (int i = 0; i < 10 && left > 0; i++) {
                var first = pool.submit(one::sweep);
                var second = pool.submit(two::sweep);
                var a = first.get();
                var b = second.get();
                assertTrue(java.util.Collections.disjoint(a, b));
                left -= a.size() + b.size();
                assertEquals(left, chainRows());
                assertFalse(settings.paused());
            }
            one.clean();
            two.clean();
            assertEquals(0, chainRows());
        }
    }

    @Test
    void rollbackOfTimedOutBatchKeepsPriorCommitAndAllowsOtherTablesAndRetry() {
        addReceipts(5);
        insert(LedgerTable.TOKEN, "other-table", Instant.now().minus(Duration.ofDays(40)), Map.of());
        var settings = batches(2, 3);
        var worker = spy(ledger);
        doCallRealMethod().doCallRealMethod().doAnswer(call -> {
            call.callRealMethod();
            throw new org.springframework.transaction.TransactionTimedOutException("synthetic timeout after first delete");
        }).doCallRealMethod().when(worker).removeRetained(eq(LedgerTable.OUTBOX), any());
        var job = new LedgerRetention(worker, settings);
        assertEquals(3, job.sweep().size());
        assertEquals(Set.of("receipt-2", "receipt-3", "receipt-4"), tasks());
        assertFalse(settings.paused());
        assertMissing(LedgerTable.TOKEN, "other-table");
        job.clean();
        assertTrue(tasks().isEmpty());
    }

    @Test
    void slowInspectionYieldsBeforeFirstWriteAndNeverSplitsAnAtomicUnit() {
        largeChain(10);
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var worker = spy(ledger);
        var settings = enforce(Kind.CHAIN);
        var slow = new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(call -> {
            var result = call.callRealMethod();
            if (slow.get()) clock.addAndGet(Duration.ofMillis(4200).toNanos());
            return result;
        }).when(worker).retentionLinks(any(), any(), anyList(), any(), anyInt());
        var job = new LedgerRetention(worker, settings, null, clock::get);
        job.clean();
        assertFalse(settings.paused());
        assertEquals(10, chainRows());
        slow.set(false);
        doAnswer(call -> {
            call.callRealMethod();
            clock.addAndGet(Duration.ofMillis(4200).toNanos());
            return null;
        }).when(worker).removeRetained(any(), any());
        job.clean();
        assertEquals(0, chainRows());
        assertFalse(settings.paused());
    }

    @Test
    void expiredBindingCycleIsOpenedOnlyAfterEveryRootIsDue() {
        var age = Instant.now().minus(Duration.ofDays(12));
        insert(LedgerTable.BINDING, "binding", age, Map.of(LedgerField.APP_ID, "tenant",
                LedgerField.SLOT_EPOCH, "4", LedgerField.CURRENT_CONTEXT, "root-3"));
        ledger.transaction(tx -> {
            for (int i = 0; i < 4; i++) {
                var context = new LedgerContextData();
                context.setAppId("tenant");
                context.setBindingDigest("binding");
                context.setOperationId("op-" + i);
                var operation = new LedgerOperationData();
                if (i > 0) operation.setSourceRootId("root-" + (i - 1));
                assertTrue(tx.insert(LedgerTable.CONTEXT, new LedgerEntry("root-" + i, 0, age,
                        new LedgerContextCodec().encode(context), Map.of(LedgerField.APP_ID, "tenant", LedgerField.STATUS, "EXPIRED"))));
                assertTrue(tx.insert(LedgerTable.OPERATION, new LedgerEntry("op-" + i, 0, age,
                        new LedgerOperationCodec().encode(operation), Map.of(LedgerField.ROOT_ID, "root-" + i,
                        LedgerField.BINDING_DIGEST, "binding", LedgerField.STATUS, "COMPLETED"))));
            }
            return null;
        });
        var settings = enforce(Kind.CHAIN);
        settings.setBatchSize(5);
        settings.setMode(Mode.OBSERVE);
        var job = new LedgerRetention(ledger, settings);
        job.clean();
        var binding = ledger.transaction(tx -> tx.read(LedgerTable.BINDING, "binding", false).orElseThrow());
        assertEquals("root-3", binding.fields().get(LedgerField.CURRENT_CONTEXT));
        settings.setMode(Mode.ENFORCE);
        job.clean();
        binding = ledger.transaction(tx -> tx.read(LedgerTable.BINDING, "binding", false).orElseThrow());
        assertEquals(1, binding.version());
        assertEquals("5", binding.fields().get(LedgerField.SLOT_EPOCH));
        assertFalse(binding.fields().containsKey(LedgerField.CURRENT_CONTEXT));
        for (int i = 0; i < 4; i++) job.clean();
        assertFalse(settings.paused());
        assertMissing(LedgerTable.BINDING, "binding");
        assertEquals(0, chainRows());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_operation", Integer.class));
    }

    @Test
    void reusedGroupDoesNotShareTaskDeadlineOrAuthorizeAMissingSession() {
        var old = Instant.now().minus(Duration.ofDays(400));
        insert(LedgerTable.CONTEXT, "root", old, Map.of());
        insert(LedgerTable.SESSION, "sid", old, Map.of(LedgerField.ROOT_ID, "root"));
        ledger.transaction(tx -> {
            for (String id : List.of("a", "b", "c")) {
                var done = id.equals("b") ? Instant.now().minus(Duration.ofDays(1)) : old;
                var fields = Map.of(LedgerField.STATUS, "DONE", LedgerField.ATTEMPTS, "1", LedgerField.LEASE_FENCE, "1",
                        LedgerField.ROOT_ID, "root", LedgerField.AVAILABLE_AT, done.toString());
                var raw = new LedgerEntry(id, 0, null, id.equals("c") ? "missing" : "sid", fields);
                assertTrue(tx.insert(LedgerTable.OUTBOX, new LedgerEntry(id, 0, null,
                        LedgerDelivery.completed(raw, done.truncatedTo(ChronoUnit.MICROS)), fields)));
            }
            return null;
        });
        jdbc.update("UPDATE auth_security_outbox SET updated_at=?", LocalDateTime.ofInstant(old, ZoneOffset.UTC));
        var settings = enforce(Kind.CHAIN, Kind.SECURITY);
        new LedgerRetention(ledger, settings).clean();
        assertFalse(settings.paused());
        assertEquals(Set.of("b", "c"), tasks());
        assertPresent(LedgerTable.SESSION, "sid");
    }

    @Test
    void actualTransactionTimeoutWhileWalkingTheGraphRollsBackAndRetries() {
        largeChain(10);
        insert(LedgerTable.TOKEN, "a-single", Instant.now().minus(Duration.ofDays(410)), Map.of());
        insert(LedgerTable.TOKEN, "z-independent", Instant.now().minus(Duration.ofDays(40)), Map.of());
        var settings = enforce(Kind.CHAIN);
        var worker = spy(ledger);
        // 让 Spring 自己在下一条 SQL 前判断超时。首条独立记录已删除，必须随整批回滚。
        doAnswer(call -> {
            Thread.sleep(5100);
            return call.callRealMethod();
        }).doCallRealMethod().when(worker).retentionLinks(any(), any(), anyList(), any(), anyInt());
        var job = new LedgerRetention(worker, settings);
        job.clean();
        assertFalse(settings.paused());
        assertPresent(LedgerTable.TOKEN, "a-single");
        assertPresent(LedgerTable.TOKEN, "z-independent");
        job.clean();
        assertEquals(0, chainRows());
        assertFalse(settings.paused());
    }

    @Test void longerProjectionProtectionSurvivesEveryRolloutMode() {
        var config = new SecurityRetentionProperties();
        config.setProjectionDoneDays(730);
        for (Mode mode : Mode.values()) {
            config.setMode(mode);
            config.afterPropertiesSet();
            assertEquals(730, config.days(Kind.PROJECTION, true));
            assertEquals(730, config.days(Kind.PROJECTION, false));
        }
        config.setProjectionDoneDays(1);
        assertEquals(365, config.days(Kind.PROJECTION, true));
    }

    @Test void exactMicrosecondAndRolloutBounds() {
        var base = Instant.parse("2026-02-28T00:00:00.123456Z");
        for (int days : new int[]{0, 1, 7, 30, 90, 365}) {
            Instant cutoff = base.plus(Duration.ofDays(days));
            assertFalse(LedgerRetention.due(cutoff, base, days));
            assertTrue(LedgerRetention.due(cutoff.plus(1, ChronoUnit.MICROS), base, days));
        }
        var config = new SecurityRetentionProperties();
        config.setChainDays(0);
        assertThrows(IllegalArgumentException.class, config::afterPropertiesSet);
        config.setChainDays(7);
        config.setEnabled(Set.of(Kind.PROJECTION));
        assertThrows(IllegalArgumentException.class, config::afterPropertiesSet);
        config.setProjectionExited(true);
        config.setMode(Mode.ENFORCE);
        assertThrows(IllegalArgumentException.class, config::afterPropertiesSet);
        config.setProofWritesEnabled(true);
        config.setCutoverAt(base);
        config.afterPropertiesSet();
        assertEquals(30, config.days(Kind.CHAIN, false));
        assertEquals(1, config.days(Kind.PROJECTION, false));
    }

    @Test void latestReferenceWinsAndNoUnprovenOrMissingParentMayBeCollected() {
        var old = Instant.now().minus(Duration.ofDays(410));
        var recent = Instant.now().minus(Duration.ofDays(3));
        insert(LedgerTable.CONTEXT, "group", old, Map.of(LedgerField.ABSOLUTE_EXPIRES_AT, old.toString()));
        insert(LedgerTable.SESSION, "closed", old, Map.of(LedgerField.ROOT_ID, "group"));
        insert(LedgerTable.TOKEN, "at", old, Map.of(LedgerField.ROOT_ID, "group", LedgerField.SID, "closed"));
        insert(LedgerTable.OPERATION, "login", old, Map.of(LedgerField.RESULT_SID, "closed",
                LedgerField.RECOVERY_EXPIRES_AT, recent.toString()));
        insert(LedgerTable.SESSION, "missing", old, Map.of(LedgerField.ROOT_ID, "absent"));
        insert(LedgerTable.TOKEN, "invalid", old, Map.of(LedgerField.TOKEN_TYPE, "unregistered"));
        insert(LedgerTable.OUTBOX, "unknown", null, Map.of(LedgerField.STATUS, "DONE"));
        insert(LedgerTable.TOKEN, "other", old, Map.of());
        jdbc.update("UPDATE auth_security_token SET authority_incarnation='previous' WHERE id='other'");
        jdbc.update("UPDATE auth_security_outbox SET updated_at=?", LocalDateTime.ofInstant(old, ZoneOffset.UTC));
        var settings = enforce(Kind.CHAIN, Kind.SECURITY, Kind.AUDIT);
        new LedgerRetention(ledger, settings).clean();
        assertFalse(settings.paused());
        assertPresent(LedgerTable.TOKEN, "at");
        assertPresent(LedgerTable.CONTEXT, "group");
        assertPresent(LedgerTable.SESSION, "missing");
        assertPresent(LedgerTable.OPERATION, "login");
        assertPresent(LedgerTable.TOKEN, "invalid");
        assertPresent(LedgerTable.OUTBOX, "unknown");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_token WHERE id='other'", Integer.class));
    }

    @Test void conflictingTokenLinkCannotMergeAndDeleteTwoExpiredContexts() {
        var expired = Instant.now().minus(Duration.ofDays(400));
        insert(LedgerTable.CONTEXT, "root-a", expired, Map.of());
        insert(LedgerTable.CONTEXT, "root-b", expired, Map.of());
        insert(LedgerTable.SESSION, "sid-a", expired, Map.of(LedgerField.ROOT_ID, "root-a"));
        insert(LedgerTable.TOKEN, "mismatch", expired, Map.of(LedgerField.ROOT_ID, "root-b",
                LedgerField.SID, "sid-a", LedgerField.FAMILY_ID, "sid-a"));
        new LedgerRetention(ledger, enforce(Kind.CHAIN)).clean();
        assertPresent(LedgerTable.CONTEXT, "root-a");
        assertPresent(LedgerTable.CONTEXT, "root-b");
        assertPresent(LedgerTable.SESSION, "sid-a");
        assertPresent(LedgerTable.TOKEN, "mismatch");
    }

    @Test void frozenCohortMatchesObservationAndReplayedEnforcementLeavesSameProtectedSet() {
        var old = Instant.now().minus(Duration.ofDays(45)).truncatedTo(ChronoUnit.MICROS);
        var chain = Instant.now().minus(Duration.ofDays(10)).truncatedTo(ChronoUnit.MICROS);
        insert(LedgerTable.CONTEXT, "root", chain, Map.of());
        insert(LedgerTable.SESSION, "sid", chain, Map.of(LedgerField.ROOT_ID, "root"));
        insert(LedgerTable.TOKEN, "credential", chain, Map.of(LedgerField.SID, "sid", LedgerField.ROOT_ID, "root"));
        ledger.transaction(tx -> {
            assertTrue(tx.insert(LedgerTable.OUTBOX, delivered("audit", old)));
            for (String prefix : new String[]{"", LedgerProjections.OUTBOX_PREFIX}) {
                var fields = Map.of(LedgerField.STATUS, "DONE", LedgerField.ATTEMPTS, "1", LedgerField.ROOT_ID, "root",
                        LedgerField.LEASE_FENCE, "1", LedgerField.AVAILABLE_AT, old.toString());
                var row = new LedgerEntry(prefix + "cleanup", 0, null, prefix + "sid", fields);
                assertTrue(tx.insert(LedgerTable.OUTBOX, new LedgerEntry(row.id(), 0, null,
                        LedgerDelivery.completed(row, old), fields)));
            }
            return null;
        });
        insert(LedgerTable.OUTBOX, "legacy", null, Map.of(LedgerField.STATUS, "DONE"));
        jdbc.update("UPDATE auth_security_outbox SET updated_at=?", LocalDateTime.ofInstant(old, ZoneOffset.UTC));
        var settings = enforce(Kind.PROJECTION, Kind.SECURITY, Kind.AUDIT, Kind.CHAIN);
        var job = new LedgerRetention(ledger, settings);
        settings.setMode(Mode.OBSERVE);
        var preview = job.sweep().stream().map(LedgerRetentionGroup.Key::id).collect(java.util.stream.Collectors.toSet());
        assertEquals(Set.of("projection:cleanup", "cleanup", "audit"), preview);
        var initial = tasks();
        assertEquals(Set.of("projection:cleanup", "cleanup", "audit", "legacy"), initial);
        settings.setMode(Mode.ENFORCE);
        settings.setEnabled(Set.of(Kind.PROJECTION));
        job.clean();
        assertEquals(Set.of("cleanup", "audit", "legacy"), tasks());
        assertPresent(LedgerTable.TOKEN, "credential");
        settings.setEnabled(Set.of(Kind.SECURITY, Kind.AUDIT, Kind.CHAIN));
        job.clean();
        var deleted = new java.util.HashSet<>(initial);
        deleted.removeAll(tasks());
        assertEquals(preview, deleted);
        assertPresent(LedgerTable.CONTEXT, "root");
        settings.setMode(Mode.OBSERVE);
        var parents = job.sweep();
        assertEquals(3, parents.size());
        settings.setMode(Mode.ENFORCE);
        assertEquals(parents, job.sweep());
        assertTrue(job.sweep().isEmpty());
        assertFalse(settings.paused());
        assertEquals(Set.of("legacy"), tasks());
        assertMissing(LedgerTable.TOKEN, "credential");
        assertMissing(LedgerTable.SESSION, "sid");
        assertMissing(LedgerTable.CONTEXT, "root");
    }

    @Test void occupiedAndOldestProtectedRowsDoNotStarveLaterRowsOrOtherWorkers() throws Exception {
        var time = Instant.now().minus(Duration.ofDays(44));
        insert(LedgerTable.TOKEN, "a", time, Map.of(LedgerField.TOKEN_TYPE, "unregistered"));
        insert(LedgerTable.TOKEN, "b", time, Map.of());
        insert(LedgerTable.TOKEN, "c", time, Map.of());
        var settings = enforce(Kind.CHAIN);
        settings.setBatchSize(1);
        var job = new LedgerRetention(ledger, settings);
        job.clean();
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            ledger.transaction(tx -> {
                tx.read(LedgerTable.TOKEN, "b", true).orElseThrow();
                try { pool.submit(job::clean).get(4, java.util.concurrent.TimeUnit.SECONDS); }
                catch (Exception failed) { throw new AssertionError(failed); }
                return null;
            });
        }
        assertMissing(LedgerTable.TOKEN, "c");
        assertPresent(LedgerTable.TOKEN, "b");
        for (int i = 0; i < 3; i++) job.clean();
        assertMissing(LedgerTable.TOKEN, "b");
        assertPresent(LedgerTable.TOKEN, "a");
    }

    @Test
    @Tag(POOLED_SAMPLE)
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "P5_SAMPLES", matches = "true")
    void syntheticCleanupWithTwoOfThreeWorkers() throws Exception {
        var expired = Instant.now().minus(Duration.ofDays(44));
        ledger.transaction(tx -> {
            for (int i = 0; i < 450; i++) {
                assertTrue(tx.insert(LedgerTable.TOKEN, new LedgerEntry("p5-" + i, 0, expired, "synthetic",
                        Map.of(LedgerField.TOKEN_TYPE, LedgerTokenKind.PREAUTH_SESSION.getValue(),
                                LedgerField.STATUS, LedgerCredentialStatus.ACTIVE.getValue()))));
            }
            return null;
        });
        int left = 450;
        // 三实例各用自己的池与暂停状态，避免把另一工作者的建连等待误当成本实例池饱和。
        try (var secondSource = pool(8); var thirdSource = pool(8);
                var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var settings = List.of(enforce(Kind.CHAIN), enforce(Kind.CHAIN), enforce(Kind.CHAIN));
            var sources = List.of(jdbc.getDataSource(), secondSource, thirdSource);
            var workers = java.util.stream.IntStream.range(0, sources.size())
                    .mapToObj(i -> new LedgerRetention(store(INCARNATION, standalone(), false, sources.get(i)), settings.get(i)))
                    .toList();
            for (int i = 1; i <= 10 && left > 0; i++) {
                long start = System.nanoTime();
                var first = pool.submit(workers.get(0)::sweep);
                var second = pool.submit(workers.get(1)::sweep);
                var one = first.get();
                var two = second.get();
                long elapsed = (System.nanoTime() - start) / 1000;
                assertFalse(settings.stream().anyMatch(SecurityRetentionProperties::paused));
                assertTrue(one.size() <= 100 && two.size() <= 100 && java.util.Collections.disjoint(one, two));
                int count = jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_token", Integer.class);
                assertEquals(left - count, one.size() + two.size());
                System.out.printf("P5 cleanup round=%d deleted=%d left=%d elapsed_us=%d%n", i, left-count, count, elapsed);
                left = count;
            }
        }
        assertEquals(0, left);
    }

    @Test
    void onlyOutboxContinuesAfterAFullPageAndStopsAtTheConfiguredLimit() {
        var settings = batches(2, 2);
        addReceipts(7);
        for (int i = 0; i < 4; i++)
            insert(LedgerTable.TOKEN, "expired-" + i, Instant.now().minus(Duration.ofDays(40)), Map.of());
        var job = new LedgerRetention(ledger, settings);
        job.clean();
        assertFalse(settings.paused());
        assertEquals(Set.of("receipt-4", "receipt-5", "receipt-6"), tasks());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_token", Integer.class));
        job.clean();
        assertTrue(tasks().isEmpty());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_token", Integer.class));
    }

    @Test
    void partialPageEndsTheSweepAndDoesNotRescanFinishedChannels() {
        var settings = batches(2, 10);
        addReceipts(3);
        var worker = spy(ledger);
        var result = new LedgerRetention(worker, settings).sweep();
        assertEquals(3, result.size());
        assertTrue(tasks().isEmpty());
        // 两笔 Outbox 事务与其余六张表各一笔。第二批未满，无须空跑其余八批。
        verify(worker, times(8)).checkRetention(any(), same(settings));
        verify(worker, times(2)).retentionPage(eq(LedgerTable.OUTBOX), eq("AUDIT"), any(), any(), anyInt());
        verify(worker).retentionPage(eq(LedgerTable.OUTBOX), eq("PROJECTION"), any(), any(), anyInt());
        verify(worker).retentionPage(eq(LedgerTable.OUTBOX), eq("SECURITY"), any(), any(), anyInt());
    }

    @Test
    void capacityIsCheckedInEveryTransactionAndStopsBeforeTheNextScan() {
        addReceipts(5);
        var settings = batches(2, 3);
        var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        io.micrometer.core.instrument.Metrics.addRegistry(registry);
        try (var pool = pool(2)) {
            var worker = spy(store(INCARNATION, standalone(), false, pool));
            // 首批提交后，另一请求占用最后一个可借连接。新事务必须重新检查当前池。
            doCallRealMethod().doAnswer(call -> {
                try (var busy = pool.getConnection()) {
                    return call.callRealMethod();
                }
            }).when(worker).checkRetention(any(), same(settings));
            var job = new LedgerRetention(worker, settings);
            assertEquals(2, job.sweep().size());
            assertTrue(settings.paused());
            assertEquals(Set.of("receipt-2", "receipt-3", "receipt-4"), tasks());
            job.clean();
            verify(worker, times(2)).checkRetention(any(), same(settings));
            verify(worker).retentionPage(eq(LedgerTable.OUTBOX), anyString(), any(), any(), anyInt());
            assertEquals(1, registry.counter("ingot.security.retention.failure", "family",
                    LedgerTable.OUTBOX.getValue(), "cause", "capacity").count());
        } finally {
            io.micrometer.core.instrument.Metrics.removeRegistry(registry);
            registry.close();
        }
    }

    @Test
    void aFailedSecondBatchRollsBackItsDeletesAndPublishesOnlyTheFirstBatch() {
        addReceipts(6);
        var settings = batches(2, 3);
        var worker = spy(ledger);
        // 第四行已经发出 DELETE 时抛错，第二个事务中的两行都必须恢复。
        doCallRealMethod().doCallRealMethod().doCallRealMethod().doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("stop after delete");
        }).when(worker).removeRetained(eq(LedgerTable.OUTBOX), any());
        var job = new LedgerRetention(worker, settings);
        var committed = job.sweep().stream().map(LedgerRetentionGroup.Key::id).collect(java.util.stream.Collectors.toSet());
        assertEquals(Set.of("receipt-0", "receipt-1"), committed);
        assertTrue(settings.paused());
        assertEquals(Set.of("receipt-2", "receipt-3", "receipt-4", "receipt-5"), tasks());
        assertTrue(job.sweep().isEmpty());
        var recovered = new LedgerRetention(ledger, batches(2, 3));
        assertEquals(4, recovered.sweep().size());
        assertTrue(tasks().isEmpty());
    }

    @Test
    void pauseBetweenCommitsPreventsEvenTheNextGuardAndDoesNotLoseTheCursor() {
        addReceipts(5);
        var settings = batches(2, 3);
        var worker = afterFirstCommit(() -> settings.setMode(Mode.PAUSED));
        var job = new LedgerRetention(worker, settings);
        assertEquals(2, job.sweep().size());
        verify(worker).checkRetention(any(), same(settings));
        settings.setMode(Mode.LEGACY);
        assertEquals(3, job.sweep().size());
        assertTrue(tasks().isEmpty());
        assertFalse(settings.paused());
    }

    @Test
    void repeatedPageTimeoutsAlertOncePerRoundUntilTheWorkerRecovers() {
        addReceipts(1);
        var settings = batches(2, 3);
        var time = new java.util.concurrent.atomic.AtomicLong();
        var worker = spy(ledger);
        var delayed = new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(call -> {
            var page = call.callRealMethod();
            if (delayed.get()) time.addAndGet(Duration.ofMillis(settings.getBudgetMillis()).toNanos());
            return page;
        }).when(worker).retentionPage(eq(LedgerTable.OUTBOX), eq("AUDIT"), any(), any(), anyInt());
        var job = new LedgerRetention(worker, settings, null, time::get);
        var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        io.micrometer.core.instrument.Metrics.addRegistry(registry);
        try {
            var alerts = registry.counter("ingot.security.retention.stalled", "family", LedgerTable.OUTBOX.getValue());
            job.clean();
            job.clean();
            assertEquals(0, alerts.count());
            job.clean();
            assertEquals(1, alerts.count());
            assertEquals(1, tasks().size());
            delayed.set(false);
            job.clean();
            assertFalse(settings.paused());
            assertTrue(tasks().isEmpty());
            assertEquals(1, alerts.count());
        } finally {
            io.micrometer.core.instrument.Metrics.removeRegistry(registry);
            registry.close();
        }
    }

    @Test
    void allOutboxBatchesShareOneDeadlineAndTheNextTableHasItsOwnBudget() {
        addReceipts(5);
        insert(LedgerTable.TOKEN, "other-table", Instant.now().minus(Duration.ofDays(40)), Map.of());
        var settings = batches(2, 3);
        var now = new java.util.concurrent.atomic.AtomicLong();
        var worker = afterFirstCommit(() -> now.addAndGet(Duration.ofMillis(settings.getBudgetMillis()).toNanos()));
        var job = new LedgerRetention(worker, settings, null, now::get);
        job.clean();
        assertEquals(Set.of("receipt-2", "receipt-3", "receipt-4"), tasks());
        verify(worker, times(7)).checkRetention(any(), same(settings));
        assertFalse(settings.paused());
        assertMissing(LedgerTable.TOKEN, "other-table");
        job.clean();
        assertTrue(tasks().isEmpty());
    }

    private JdbcSecurityLedger afterFirstCommit(Runnable after) {
        var worker = spy(ledger);
        doAnswer(call -> {
            call.callRealMethod();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { after.run(); }
            });
            return null;
        }).doCallRealMethod().when(worker).checkRetention(any(), any());
        return worker;
    }

    private SecurityRetentionProperties batches(int size, int count) {
        var settings = new SecurityRetentionProperties();
        settings.setBatchSize(size);
        settings.setOutboxBatches(count);
        settings.afterPropertiesSet();
        return settings;
    }

    private void addReceipts(int count) {
        ledger.transaction(tx -> {
            var old = tx.now().minus(Duration.ofDays(400));
            for (int i = 0; i < count; i++)
                assertTrue(tx.insert(LedgerTable.OUTBOX, delivered("receipt-" + i, old)));
            return null;
        });
        assertEquals(count, jdbc.update("UPDATE auth_security_outbox SET updated_at=available_at"));
    }

    @Test
    void multipleObservationPagesCannotTurnProposalsIntoShortRetentionDeletes() {
        var settings = batches(2, 4);
        settings.setMode(Mode.OBSERVE);
        ledger.transaction(tx -> {
            var old = tx.now().minus(Duration.ofDays(31));
            for (int i = 0; i < 5; i++)
                assertTrue(tx.insert(LedgerTable.OUTBOX, delivered("recent-" + i, old)));
            return null;
        });
        jdbc.update("UPDATE auth_security_outbox SET updated_at=available_at");
        var initial = tasks();
        var job = new LedgerRetention(ledger, settings);
        assertEquals(5, job.sweep().size());
        assertEquals(initial, tasks());
        settings.setMode(Mode.LEGACY);
        assertTrue(job.sweep().isEmpty());
        assertEquals(initial, tasks());
        assertFalse(settings.paused());
    }

    @Test
    void protectedRowsChargeThePageWithoutRestartingAnEarlierChannel() {
        addReceipts(1);
        for (int i = 0; i < 3; i++)
            insert(LedgerTable.OUTBOX, "unproven-" + i, null,
                    Map.of(LedgerField.STATUS, LedgerOutboxStatus.DONE.getValue(), LedgerField.ROOT_ID, "unconfirmed"));
        jdbc.update("UPDATE auth_security_outbox SET updated_at=UTC_TIMESTAMP(6) - INTERVAL 400 DAY WHERE id LIKE 'unproven-%'");
        var settings = batches(2, 4);
        var worker = spy(ledger);
        assertEquals(1, new LedgerRetention(worker, settings).sweep().size());
        verify(worker).retentionPage(eq(LedgerTable.OUTBOX), eq("AUDIT"), any(), any(), anyInt());
        verify(worker, times(3)).retentionPage(eq(LedgerTable.OUTBOX), eq("SECURITY"), any(), any(), anyInt());
        assertEquals(Set.of("unproven-0", "unproven-1", "unproven-2"), tasks());
        assertFalse(settings.paused());
    }

    @Test
    void legacyScanDoesNotSpendItsCursorOnTheShorterObservationWindow() {
        var settings = new SecurityRetentionProperties();
        settings.setBatchSize(2);
        var job = new LedgerRetention(ledger, settings);
        var now = Instant.now();
        // 预演会关注这两行。在 legacy 下它们不能吞掉本轮最后一个名额并把游标留在未来。
        insert(LedgerTable.TOKEN, "recent", now.minus(Duration.ofDays(8)), Map.of());
        ledger.transaction(tx -> tx.insert(LedgerTable.OUTBOX, delivered("receipt", now.minus(Duration.ofDays(31)))));
        for (int round = 1; round <= 2; round++) {
            insert(LedgerTable.TOKEN, "due-" + round, now.minus(Duration.ofDays(33 - round)), Map.of());
            insert(LedgerTable.OUTBOX, "audit-" + round, null, Map.of());
            jdbc.update("UPDATE auth_security_outbox SET updated_at = available_at");
            job.clean();
            assertMissing(LedgerTable.TOKEN, "due-" + round);
            assertMissing(LedgerTable.OUTBOX, "audit-" + round);
            assertPresent(LedgerTable.TOKEN, "recent");
            assertPresent(LedgerTable.OUTBOX, "receipt");
        }
    }

    /**
     * <p>按真实调度间隔连续跨过 5 批到期边界。使用首装的原保留期，历史时间只写入本测试库。</p>
     */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "LEDGER_TEST_RETENTION_LOAD", matches = "true")
    void scheduledCleanupKeepsUpWithNewDeadlinesAndPreservesForegroundReads() throws Exception {
        var settings = new SecurityRetentionProperties();
        settings.setProofWritesEnabled(true);
        settings.setConfirmationEnabled(true);
        settings.afterPropertiesSet();
        assertEquals(Mode.LEGACY, settings.getMode());
        assertEquals(365, settings.days(Kind.AUDIT, false));
        assertEquals(30, settings.days(Kind.CHAIN, false));
        var timer = LedgerRetention.class.getMethod("clean")
                .getAnnotation(org.springframework.scheduling.annotation.Scheduled.class);
        assertEquals(60_000, timer.fixedDelay());
        try (var connections = pool(8)) {
            var db = store(INCARNATION, standalone(), false, connections);
            var cleanup = new LedgerRetention(db, settings);
            insert(LedgerTable.TOKEN, "live", Instant.now().plus(Duration.ofDays(2)),
                    Map.of(LedgerField.STATUS, LedgerCredentialStatus.ACTIVE.getValue()));
            insert(LedgerTable.OUTBOX, "legacy", null, Map.of(LedgerField.STATUS, LedgerOutboxStatus.DONE.getValue()));
            insert(LedgerTable.OUTBOX, "pending", null, Map.of(LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue()));
            jdbc.update("UPDATE auth_security_outbox SET updated_at = UTC_TIMESTAMP(6) - INTERVAL 400 DAY");
            var due = new java.util.HashMap<String, Instant>();
            db.transaction(tx -> {
                var start = tx.now();
                for (int i = 0; i < 450; i++) {
                    var at = i < 150 ? start.minusSeconds(300) : start.plusSeconds(30 + (i - 150) / 60 * 60L);
                    due.put("receipt-" + i, at);
                    due.put("token-" + i, at);
                    assertTrue(tx.insert(LedgerTable.OUTBOX, delivered("receipt-" + i, at.minus(Duration.ofDays(365)))));
                    assertTrue(tx.insert(LedgerTable.TOKEN, new LedgerEntry("token-" + i, 0, at.minus(Duration.ofDays(30)),
                            "synthetic", Map.of(LedgerField.TOKEN_TYPE, LedgerTokenKind.PREAUTH_SESSION.getValue(),
                            LedgerField.STATUS, LedgerCredentialStatus.REVOKED.getValue()))));
                }
                return null;
            });
            assertEquals(450, jdbc.update("UPDATE auth_security_outbox SET updated_at = available_at WHERE id LIKE 'receipt-%'"));
            try (var reads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var running = new java.util.concurrent.atomic.AtomicBoolean(true);
                var reader = reads.submit(() -> {
                    int count = 0;
                    while (running.get()) {
                        db.transaction(tx -> tx.read(LedgerTable.TOKEN, "live", false).orElseThrow());
                        count++;
                        Thread.sleep(100);
                    }
                    return count;
                });
                try {
                    for (int round = 0; round <= 5; round++) {
                        if (round > 0) Thread.sleep(timer.fixedDelay());
                        var now = db.transaction(JdbcSecurityLedger::now);
                        long start = System.nanoTime();
                        cleanup.clean();
                        long elapsed = (System.nanoTime() - start) / 1000;
                        assertFalse(settings.paused());
                        assertFalse(reader.isDone());
                        assertPresent(LedgerTable.OUTBOX, "pending");
                        assertPresent(LedgerTable.OUTBOX, "legacy");
                        assertPresent(LedgerTable.TOKEN, "live");
                        var remaining = new java.util.HashSet<>(tasks());
                        remaining.addAll(jdbc.queryForList("SELECT id FROM auth_security_token", String.class));
                        int tokens = 0, receipts = 0;
                        for (var id : Set.copyOf(due.keySet())) {
                            if (remaining.contains(id)) continue;
                            assertTrue(due.remove(id).isBefore(now), "premature deletion");
                            if (id.startsWith("token-")) tokens++;
                            else receipts++;
                        }
                        assertEquals(due.size() + 3, remaining.size());
                        assertTrue(tokens <= settings.getBatchSize() && receipts <= settings.getBatchSize());
                        long debt = due.values().stream().filter(t -> t.isBefore(now)).count();
                        System.out.printf("RETENTION_PROBE round=%d tokens=%d receipts=%d dueLeft=%d elapsedUs=%d%n",
                                round, tokens, receipts, debt, elapsed);
                        if (round >= 2) assertEquals(0, debt);
                    }
                    assertTrue(due.isEmpty());
                } finally {
                    running.set(false);
                    long total = reader.get();
                    System.out.printf("RETENTION_PROBE foreground=%d%n", total);
                    assertTrue(total > 0);
                }
            }
        }
    }

    /** 使用真实固定延迟，将各分钟的到期量集中到该轮之前。单独核对撤下和恢复一个工作者后的积压。 */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "LEDGER_TEST_RETENTION_LOAD", matches = "true")
    void threeWorkersDrainReceiptsAfterAWorkerLossAndBursts() throws Exception {
        verifyDrain(1);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "LEDGER_TEST_RETENTION_LOAD", matches = "true")
    void optionalBatchesCatchUpDuringWorkerLossAndBursts() throws Exception {
        verifyDrain(6);
    }

    private void verifyDrain(int batches) throws Exception {
        var schedule = LedgerRetention.class.getMethod("clean")
                .getAnnotation(org.springframework.scheduling.annotation.Scheduled.class);
        assertEquals(60_000, schedule.fixedDelay());
        if (!standalone()) assertThreeOnlineMembers();
        int[] rates = {5, 5, 5, 10, 20};
        var due = new java.util.HashMap<String, Instant>();
        try (var first = pool(8); var second = pool(8); var third = pool(8);
                var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var settings = new java.util.ArrayList<SecurityRetentionProperties>();
            var workers = new java.util.ArrayList<LedgerRetention>();
            for (var source : java.util.List.of(first, second, third)) {
                var config = new SecurityRetentionProperties();
                assertEquals(1, config.getOutboxBatches());
                config.setOutboxBatches(batches);
                config.setProofWritesEnabled(true);
                config.setConfirmationEnabled(true);
                config.afterPropertiesSet();
                assertEquals(Mode.LEGACY, config.getMode());
                assertEquals(100, config.getBatchSize());
                settings.add(config);
                workers.add(new LedgerRetention(store(INCARNATION, standalone(), false, source), config));
            }
            var db = store(INCARNATION, standalone(), false, first);
            insert(LedgerTable.OUTBOX, "unproven", null, Map.of(LedgerField.STATUS, LedgerOutboxStatus.DONE.getValue()));
            insert(LedgerTable.OUTBOX, "not-done", null, Map.of(LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue()));
            jdbc.update("UPDATE auth_security_outbox SET updated_at = UTC_TIMESTAMP(6) - INTERVAL 400 DAY");
            // 在受限事务中分批造数，所有截止仍由同一次数据库读时确定。
            var firstDeadline = db.transaction(JdbcSecurityLedger::now).minusSeconds(20);
            for (int minute = 0; minute < rates.length; minute++) {
                var deadline = firstDeadline.plusSeconds(60L * minute);
                int rows = rates[minute] * 60;
                for (int offset = 0; offset < rows; offset += 100) {
                    int begin = offset;
                    String prefix = "batch-" + minute + "-";
                    db.transaction(tx -> {
                        for (int item = begin; item < Math.min(begin + 100, rows); item++) {
                            String id = prefix + item;
                            due.put(id, deadline);
                            assertTrue(tx.insert(LedgerTable.OUTBOX, delivered(id, deadline.minus(Duration.ofDays(365)))));
                        }
                        return null;
                    });
                }
            }
            assertEquals(due.size(), jdbc.update(
                    "UPDATE auth_security_outbox SET updated_at = available_at WHERE id LIKE 'batch-%'"));
            insert(LedgerTable.TOKEN, "live", Instant.now().plus(Duration.ofDays(2)),
                    Map.of(LedgerField.STATUS, LedgerCredentialStatus.ACTIVE.getValue()));
            var running = new java.util.concurrent.atomic.AtomicBoolean(true);
            var reader = executor.submit(() -> {
                var durations = new java.util.ArrayList<Long>();
                while (running.get()) {
                    long start = System.nanoTime();
                    db.transaction(tx -> tx.read(LedgerTable.TOKEN, "live", false).orElseThrow());
                    durations.add((System.nanoTime() - start) / 1000);
                    Thread.sleep(100);
                }
                return durations;
            });
            try {
                for (int round = 0; round < 16 && !due.isEmpty(); round++) {
                    if (round > 0) Thread.sleep(schedule.fixedDelay());
                    int count = round == 2 || round == 3 ? 2 : 3;
                    int rate = round < rates.length ? rates[round] : 0;
                    var before = db.transaction(JdbcSecurityLedger::now);
                    var start = System.nanoTime();
                    var results = workers.stream().limit(count).map(worker -> executor.submit(worker::sweep)).toList();
                    var deleted = new java.util.HashSet<String>();
                    for (var result : results) {
                        var batch = result.get();
                        assertTrue(batch.size() <= batches * 100);
                        for (var key : batch) {
                            assertEquals(LedgerTable.OUTBOX, key.table());
                            assertTrue(deleted.add(key.id()), "workers selected the same receipt");
                            var deadline = due.remove(key.id());
                            assertNotNull(deadline, "worker selected a protected or previously deleted receipt");
                            assertTrue(deadline.isBefore(before), "premature deletion");
                        }
                    }
                    long elapsed = (System.nanoTime() - start) / 1000;
                    assertFalse(settings.stream().anyMatch(SecurityRetentionProperties::paused));
                    assertFalse(reader.isDone());
                    var remaining = tasks();
                    assertTrue(remaining.containsAll(Set.of("unproven", "not-done")));
                    assertTrue(remaining.containsAll(due.keySet()));
                    assertEquals(due.size() + 2, remaining.size());
                    long debt = due.values().stream().filter(deadline -> deadline.isBefore(before)).count();
                    System.out.printf("RETENTION_RATE batches=%d round=%d workers=%d rate=%d deleted=%d dueLeft=%d elapsedUs=%d%n",
                            batches, round, count, rate, deleted.size(), debt, elapsed);
                    if (batches == 1 && round == 4) assertTrue(debt >= 1400, "single batch budget exceeded");
                    if (batches == 6) assertEquals(0, debt, "newly due receipts must drain in this round");
                }
            } finally {
                running.set(false);
                var durations = reader.get();
                assertFalse(durations.isEmpty());
                durations.sort(Long::compare);
                System.out.printf("RETENTION_READ batches=%d reads=%d p95Us=%d maxUs=%d%n",
                        batches, durations.size(), durations.get(Math.ceilDiv(durations.size() * 95, 100) - 1), durations.getLast());
            }
            assertPresent(LedgerTable.TOKEN, "live");
            assertTrue(due.isEmpty(), "eligible backlog did not drain after arrivals stopped");
            if (!standalone()) assertThreeOnlineMembers();
            System.out.printf("RETENTION_DONE batches=%d standalone=%s protected=2%n", batches, standalone());
        }
    }

    /** 固定到期量对照，不把执行时间当作真实的每轮耗时。 */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "LEDGER_TEST_RETENTION_LOAD", matches = "true")
    void outboxCapacityAfterSixtyFiveSecondsAtTwentyPerSecond() throws Exception {
        if (!standalone()) assertThreeOnlineMembers();
        verifyBatchCeiling(2, 6, 100);
        verifyBatchCeiling(2, 7, 0);
        verifyBatchCeiling(1, 10, 300);
        if (!standalone()) assertThreeOnlineMembers();
    }

    private void verifyBatchCeiling(int workers, int limit, int expectedDebt) throws Exception {
        assertTrue(tasks().isEmpty());
        addReceipts(65 * 20);
        var remaining = new java.util.HashSet<>(tasks());
        assertEquals(1300, remaining.size());
        try (var first = pool(8); var second = pool(8);
                var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var settings = new java.util.ArrayList<SecurityRetentionProperties>();
            var jobs = new java.util.ArrayList<LedgerRetention>();
            for (var source : java.util.List.of(first, second).subList(0, workers)) {
                var config = new SecurityRetentionProperties();
                config.setOutboxBatches(limit);
                config.setProofWritesEnabled(true);
                config.setConfirmationEnabled(true);
                config.afterPropertiesSet();
                settings.add(config);
                jobs.add(new LedgerRetention(store(INCARNATION, standalone(), false, source), config));
            }
            long start = System.nanoTime();
            var results = jobs.stream().map(job -> executor.submit(job::sweep)).toList();
            for (var result : results) {
                var removed = result.get();
                assertTrue(removed.size() <= 100 * limit);
                for (var key : removed) {
                    assertEquals(LedgerTable.OUTBOX, key.table());
                    assertTrue(remaining.remove(key.id()), "unknown or duplicate receipt");
                }
            }
            long elapsed = (System.nanoTime() - start) / 1000;
            assertFalse(settings.stream().anyMatch(SecurityRetentionProperties::paused));
            assertEquals(expectedDebt, remaining.size());
            assertEquals(remaining, tasks());
            System.out.printf("RETENTION_LIMIT workers=%d batches=%d due=1300 dueLeft=%d elapsedUs=%d%n",
                    workers, limit, remaining.size(), elapsed);
        }
        if (!remaining.isEmpty()) {
            var retry = new LedgerRetention(ledger, batches(100, limit));
            assertEquals(expectedDebt, retry.sweep().size());
            assertTrue(tasks().isEmpty());
        }
    }

    private SecurityRetentionProperties enforce(Kind... kinds) {
        var settings = new SecurityRetentionProperties();
        settings.setProofWritesEnabled(true);
        settings.setMode(Mode.ENFORCE);
        settings.setCutoverAt(Instant.now());
        settings.setProjectionExited(true);
        settings.setEnabled(Set.of(kinds));
        settings.afterPropertiesSet();
        return settings;
    }

    private Set<String> tasks() {
        return Set.copyOf(jdbc.queryForList("SELECT id FROM auth_security_outbox", String.class));
    }
}
