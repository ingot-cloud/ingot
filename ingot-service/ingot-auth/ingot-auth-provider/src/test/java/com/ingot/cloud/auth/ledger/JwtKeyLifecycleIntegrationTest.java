package com.ingot.cloud.auth.ledger;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.auth.config.AuthServerJwkConfiguration;
import com.ingot.framework.authorization.SdkAuthorizationException;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.utils.SecretPolicy;
import com.ingot.framework.eventbus.InvalidationBus;
import com.ingot.framework.security.core.InSecurityProperties;
import com.ingot.framework.eventbus.config.EventBusProperties;
import com.ingot.framework.eventbus.redis.RedisInvalidationBus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 隔离 MySQL 和可选 Redis 验证跨节点轮换、策略、签发成本与损坏拒绝。 */
@EnabledIfEnvironmentVariable(named = "LEDGER_TEST_JDBC_URL", matches = ".+/ingot_ledger_test.*")
class JwtKeyLifecycleIntegrationTest extends LedgerMysqlFixture {
    private final Instant deadline = Instant.now().plusSeconds(3600);
    private final Duration lifetime = Duration.ofDays(1);

    private LedgerSigningKeys node(JdbcSecurityLedger db, SigningKeyHints hints) {
        return new LedgerSigningKeys(db, lifetime, Duration.ofHours(2), lifetime, hints);
    }

    private String prepared() {
        return jdbc.queryForObject("SELECT id FROM auth_security_signing_key WHERE status='PREPARED'", String.class);
    }

    private void expire(String kid) {
        ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.SIGNING_KEY, kid, true).orElseThrow();
            assertTrue(tx.compareAndSet(LedgerTable.SIGNING_KEY, row.version(), new LedgerEntry(kid,
                    row.version() + 1, tx.now().minusSeconds(1), row.payload(), row.fields())));
            return null;
        });
    }

    @Test void filteredKeysHonorDatabaseRetirementDeadlineEvenAlongsideSigningKey() {
        var keys = node(ledger, new SigningKeyHints(INCARNATION, null));
        String old = keys.forSigning(deadline).getKeyID();
        expire(old);
        String active = keys.forSigning(deadline).getKeyID();
        var requested = Set.of(old, active);
        assertEquals(2, keys.publicKeys(requested).size());
        ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.SIGNING_KEY, old, true).orElseThrow();
            var fields = new java.util.EnumMap<>(row.fields());
            fields.put(LedgerField.RETIRE_AFTER, tx.now().minusSeconds(1).toString());
            assertTrue(tx.compareAndSet(LedgerTable.SIGNING_KEY, row.version(), new LedgerEntry(old,
                    row.version() + 1, row.expiresAt(), row.payload(), fields)));
            return null;
        });
        var remaining = keys.publicKeys(requested);
        assertEquals(1, remaining.size());
        assertNotNull(remaining.getKeyByKeyId(active));
    }

    @Test void concurrentPreparationAndActivationNeverExposePreparedKey() throws Exception {
        var first = node(ledger, new SigningKeyHints(INCARNATION, null));
        var second = node(store(INCARNATION, true), new SigningKeyHints(INCARNATION, null));
        first.prepare();
        assertTrue(first.publicKeys().isEmpty());
        var original = first.select(deadline);
        String old = original.key().getKeyID();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(first::prepare);
            var two = pool.submit(second::prepare);
            one.get();
            two.get();
            String next = prepared();
            assertEquals(1, first.publicKeys().size());
            assertTrue(second.publicKeys(Set.of(next)).isEmpty());
            assertNull(jdbc.queryForObject("SELECT expires_at FROM auth_security_signing_key WHERE status='PREPARED'", String.class));
            expire(old);
            var a = pool.submit(() -> first.forSigning(deadline).getKeyID());
            var b = pool.submit(() -> second.forSigning(deadline).getKeyID());
            assertEquals(next, a.get());
            assertEquals(next, b.get());
            assertEquals(2, first.publicKeys().size());
            assertTrue(original.available());
            first.revoke(old);
            assertFalse(original.available());
            assertEquals(1, second.publicKeys().size());
        }
    }

    @Test void lostNotificationDoesNotAuthorizeOldRowsAndEmergencyDropsStandby() {
        var hint = new SigningKeyHints(INCARNATION, null);
        var user = node(ledger, hint);
        var admin = node(store(INCARNATION, true), new SigningKeyHints(INCARNATION, null));
        var first = user.select(deadline);
        admin.prepare();
        var next = prepared();
        admin.rotate(first.key().getKeyID(), next);
        assertEquals(first.key().getKeyID(), hint.get());
        var signed = user.select(deadline);
        assertEquals(next, signed.key().getKeyID());
        admin.prepare();
        var unused = prepared();
        admin.revoke(next);
        assertFalse(signed.available());
        String newId = user.forSigning(deadline).getKeyID();
        assertNotEquals(unused, newId);
        assertTrue(user.publicKeys(Set.of(next, unused)).isEmpty());
        jdbc.update("UPDATE auth_security_signing_key SET payload='bad' WHERE id=?", newId);
        assertThrows(DataAccessException.class, () -> user.forSigning(deadline));
    }

    @Test void disabledPreparationAndMissingStandbyFallBackWithoutUsingExpiredKey() {
        var normal = new LedgerSigningKeys(ledger, lifetime, Duration.ZERO);
        String old = normal.forSigning(deadline).getKeyID();
        normal.prepare();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_signing_key", Integer.class));
        var keys = node(ledger, new SigningKeyHints(INCARNATION, null));
        keys.prepare();
        jdbc.update("DELETE FROM auth_security_signing_key WHERE status='PREPARED'");
        expire(old);
        assertNotEquals(old, keys.forSigning(deadline).getKeyID());
    }

    @Test void stalePreparationAndUnavailableBroadcastDoNotControlRotation() {
        var bus = mock(InvalidationBus.class);
        when(bus.subscribe(eq(SigningKeyHints.Changed.class), any())).thenThrow(new IllegalStateException());
        doThrow(new IllegalStateException()).when(bus).publish(any());
        var hints = new SigningKeyHints(INCARNATION, bus);
        var keys = node(ledger, hints);
        String old = keys.forSigning(deadline).getKeyID();
        keys.prepare();
        assertNull(hints.get());
        String orphan = prepared();
        ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.CONTROL, JdbcSecurityLedger.CONTROL_ID, true).orElseThrow();
            String stale = row.payload().replace("\"preparedForSigningKeyId\":\"" + old, "\"preparedForSigningKeyId\":\"other");
            assertNotEquals(stale, row.payload());
            assertTrue(tx.compareAndSet(LedgerTable.CONTROL, row.version(), new LedgerEntry(row.id(),
                    row.version() + 1, row.expiresAt(), stale, row.fields())));
            return null;
        });
        expire(old);
        String active = keys.forSigning(deadline).getKeyID();
        assertNotEquals(orphan, active);
        assertNotEquals(old, active);
        assertTrue(keys.publicKeys(Set.of(orphan)).isEmpty());
        verify(bus, atLeastOnce()).publish(any());
    }

    @Test void registeredRequestsNeedMatchingIndependentAuthority() {
        var actor = new AuthorizationContext(AuthorizationDomain.PLATFORM, null, "account", "member");
        var properties = new LedgerProperties();
        properties.setIncarnation(INCARNATION);
        var keys = node(ledger, new SigningKeyHints(INCARNATION, null));
        String old = keys.forSigning(deadline).getKeyID();
        keys.prepare();
        String target = prepared();
        var ops = new JwtKeyOperations(ledger, keys, properties, new InSecurityProperties());
        var cmd = new JwtKeyOperations.Command(UUID.randomUUID().toString(), old, "planned", null, null, null);
        assertThrows(SdkAuthorizationException.class, () -> ops.submit("rotate", cmd, actor, "local"));
        try (var policy = mockStatic(SecretPolicy.class, CALLS_REAL_METHODS)) {
            policy.when(SecretPolicy::managed).thenReturn(true);
            policy.when(() -> SecretPolicy.jwtApprovals(INCARNATION)).thenReturn(List.of());
            assertThrows(SdkAuthorizationException.class, () -> ops.submit("revoke", cmd, actor, "local"));
            var operation = ops.submit("rotate", cmd, actor, "local");
            assertEquals(target, operation.targetKid());
            assertEquals(operation, ops.submit("rotate", cmd, actor, "local"));
            var altered = new JwtKeyOperations.Command(cmd.requestId(), old, "different", null, null, null);
            assertThrows(SdkAuthorizationException.class, () -> ops.submit("rotate", altered, actor, "local"));
            var wrong = new SecretPolicy.JwtApproval(cmd.requestId(), "rotate", old, "wrong");
            policy.when(() -> SecretPolicy.jwtApprovals(INCARNATION)).thenReturn(List.of(wrong));
            ops.reconcile();
            assertEquals("PENDING", ops.lookup(cmd.requestId()).status());
            var accepted = new SecretPolicy.JwtApproval(cmd.requestId(), "rotate", old, target);
            policy.when(() -> SecretPolicy.jwtApprovals(INCARNATION)).thenReturn(List.of(accepted));
            ops.reconcile();
            ops.reconcile();
            assertEquals("APPLIED", ops.lookup(cmd.requestId()).status());
            assertEquals(target, keys.forSigning(deadline).getKeyID());
            var emergency = new JwtKeyOperations.Command(UUID.randomUUID().toString(), target, "incident", "确认吊销", null, null);
            ops.submit("revoke", emergency, actor, "local");
            policy.when(() -> SecretPolicy.allows(SecretPolicy.JWT, target)).thenReturn(false);
            var revoked = new SecretPolicy.JwtApproval(emergency.requestId(), "revoke", target, null);
            policy.when(() -> SecretPolicy.jwtApprovals(INCARNATION)).thenReturn(List.of(revoked));
            ops.reconcile();
            var result = ops.lookup(emergency.requestId());
            assertEquals("APPLIED", result.status());
            assertNotEquals(target, result.targetKid());
            assertEquals(result.targetKid(), keys.forSigning(deadline).getKeyID());
            assertEquals(2, ops.inventory().operations().size());
        }
    }

    @Test void staleApprovalConflictsAndHistoricalRevocationLeavesActiveKeyIntact() {
        var actor = new AuthorizationContext(AuthorizationDomain.PLATFORM, null, "account", "member");
        var properties = new LedgerProperties();
        properties.setIncarnation(INCARNATION);
        var keys = node(ledger, new SigningKeyHints(INCARNATION, null));
        String old = keys.forSigning(deadline).getKeyID();
        var ops = new JwtKeyOperations(ledger, keys, properties, new InSecurityProperties());
        try (var policy = mockStatic(SecretPolicy.class, CALLS_REAL_METHODS)) {
            policy.when(SecretPolicy::managed).thenReturn(true);
            policy.when(() -> SecretPolicy.jwtApprovals(INCARNATION)).thenReturn(List.of());
            var cmd = new JwtKeyOperations.Command(UUID.randomUUID().toString(), old, "maintenance", null, null, null);
            var op = ops.submit("rotate", cmd, actor, "local");
            expire(old);
            String current = keys.forSigning(deadline).getKeyID();
            var late = new SecretPolicy.JwtApproval(op.requestId(), "rotate", old, op.targetKid());
            policy.when(() -> SecretPolicy.jwtApprovals(INCARNATION)).thenReturn(List.of(late));
            ops.reconcile();
            assertEquals("CONFLICT", ops.lookup(op.requestId()).status());
            var revoke = new JwtKeyOperations.Command(UUID.randomUUID().toString(), old, "incident", "确认吊销", null, null);
            ops.submit("revoke", revoke, actor, "local");
            policy.when(() -> SecretPolicy.allows(SecretPolicy.JWT, old)).thenReturn(false);
            var accepted = new SecretPolicy.JwtApproval(revoke.requestId(), "revoke", old, null);
            policy.when(() -> SecretPolicy.jwtApprovals(INCARNATION)).thenReturn(List.of(accepted));
            ops.reconcile();
            assertEquals("APPLIED", ops.lookup(revoke.requestId()).status());
            assertNull(ops.lookup(revoke.requestId()).targetKid());
            assertEquals(current, keys.forSigning(deadline).getKeyID());
            assertEquals(2, ops.inventory().keys().size());
        }
    }

    @Test void hotEncodingUsesTwoShortTransactionsAndTwoJoinedReads() {
        var transactions = new AtomicInteger();
        var statements = new ArrayList<String>();
        var source = new DelegatingDataSource(dataSource) {
            @Override public Connection getConnection() throws java.sql.SQLException {
                Connection db = super.getConnection();
                transactions.incrementAndGet();
                return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                        (proxy, method, args) -> {
                            if ("prepareStatement".equals(method.getName())) statements.add((String) args[0]);
                            try { return method.invoke(db, args); }
                            catch (InvocationTargetException failure) { throw failure.getCause(); }
                        });
            }
        };
        var keys = node(store(INCARNATION, true, false, source), new SigningKeyHints(INCARNATION, null));
        var encoder = new AuthServerJwkConfiguration().ledgerJwtEncoder(keys);
        var params = JwtEncoderParameters.from(JwtClaimsSet.builder().subject("sample").expiresAt(deadline).build());
        var kid = encoder.encode(params).getHeaders().get("kid");
        long[] times = new long[100];
        for (int i = 0; i < times.length; i++) {
            transactions.set(0);
            statements.clear();
            long start = System.nanoTime();
            assertEquals(kid, encoder.encode(params).getHeaders().get("kid"));
            times[i] = System.nanoTime() - start;
            assertEquals(2, transactions.get());
            assertEquals(2, statements.stream().filter(q -> q.contains("auth_security_signing_key")).count());
            assertTrue(statements.stream().noneMatch(q -> q.startsWith("UPDATE") || q.startsWith("INSERT")));
        }
        Arrays.sort(times);
        System.out.printf(Locale.ROOT, "JWT sample n=100 p95=%.2fms p99=%.2fms%n", times[94]/1e6, times[98]/1e6);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "JWK_TEST_REDIS_PORT", matches = "[0-9]+")
    void redisClearsPeerOnlyAfterCommit() throws Exception {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("JWK_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        var listener = new RedisMessageListenerContainer();
        listener.setConnectionFactory(factory);
        listener.afterPropertiesSet();
        listener.start();
        try {
            var redis = new StringRedisTemplate(factory);
            var mapper = new ObjectMapper();
            var props = new EventBusProperties();
            var a = new RedisInvalidationBus(redis, listener, mapper, props, "a");
            var b = new RedisInvalidationBus(redis, listener, mapper, props, "b");
            try (var sender = new SigningKeyHints(INCARNATION, a);
                 var peer = new SigningKeyHints(INCARNATION, b);
                 var other = new SigningKeyHints("elsewhere", b)) {
                peer.remember("old");
                other.remember("old");
                assertThrows(DataAccessException.class, () -> ledger.transaction(tx -> {
                    sender.changed();
                    throw new IllegalStateException();
                }));
                assertEquals("old", peer.get());
                ledger.transaction(tx -> { sender.changed(); return null; });
                for (int i = 0; i < 100 && peer.get() != null; i++) Thread.sleep(20);
                assertNull(peer.get());
                assertEquals("old", other.get());
            }
        } finally {
            listener.destroy();
            factory.destroy();
        }
    }
}
