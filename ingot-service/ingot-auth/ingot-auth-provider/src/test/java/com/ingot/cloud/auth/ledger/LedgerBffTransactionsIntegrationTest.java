package com.ingot.cloud.auth.ledger;

import org.mockito.Mockito;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import com.ingot.framework.security.oauth2.server.authorization.SecurityMutationTransport;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties;
import com.ingot.framework.commons.model.security.CredentialGrace;
import java.security.Principal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.ingot.cloud.auth.api.model.dto.*;
import com.ingot.cloud.auth.service.biz.*;
import com.ingot.cloud.iam.api.model.dto.user.*;
import com.ingot.cloud.iam.api.rpc.RemoteIamOrganizationService;
import com.ingot.framework.commons.constants.BffConstants;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.iam.*;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.authentication.AuthenticatedMemberBinder;
import com.ingot.framework.security.oauth2.server.authorization.session.concurrency.SessionConcurrencyRule;
import com.ingot.framework.security.oauth2.server.authorization.token.AbsoluteTokenExpiry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.client.*;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenGenerator;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/**
 * <p>真实MySQL验证BFF原子替换、代次/交付与注销竞争；JWT和IAM为夹具，真实网络验收另行执行。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerBffTransactionsIntegrationTest extends LedgerMysqlFixture {
    private RegisteredClient client;
    LedgerAuthorizations authorizations;
    LedgerBffTransactions bff;
    private LedgerSwitchIssuance switches;
    private StrictOrganizationTokenVerifier verifier;
    private RemoteIamOrganizationService iam;
    private LedgerBffSettings settings;
    private AuthBinding binding;
    private final AtomicInteger computations = new AtomicInteger();
    private Runnable generationRace = () -> { };

    @BeforeEach
    void prepareBff() {
        connectBff();
        newBinding();
    }

    boolean compactWriter() { return false; }

    String appId = BffConstants.APP_TENANT;
    AuthorizationDomain domain = AuthorizationDomain.TENANT;

    void connectBff() {
        client = RegisteredClient.withId("registered").clientId("client").scope("system")
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE).authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("https://example.test/callback").build();
        var clients = new InMemoryRegisteredClientRepository(client);
        authorizations = new LedgerAuthorizations(ledger, new LedgerAuthorizationCodec(clients), clients,
                mock(AuthenticatedMemberBinder.class), user -> SessionConcurrencyRule.unlimited(), Set.of("client"));
        verifier = mock(StrictOrganizationTokenVerifier.class);
        when(verifier.verify(any())).thenAnswer(call -> {
            TenantSessionProof proof = call.getArgument(0);
            return authorizations.resolveAccessToken(proof.accessToken(), proof.sid()).orElseThrow(() -> new BizException(BffErrorCode.TOKEN_INVALID));
        });
        when(verifier.deadline(any(), any())).thenAnswer(call -> ((TenantSessionProof) call.getArgument(0)).notAfter());
        iam = mock(RemoteIamOrganizationService.class);
        when(iam.recoveryAccount(any())).thenReturn(R.ok(true));
        when(iam.sessionIdentity(any())).thenAnswer(call -> {
            SessionIdentityQuery query = call.getArgument(0);
            return R.ok(identity(query.accountId(), query.tenantId()));
        });
        when(iam.identity(any())).thenAnswer(call -> {
            OrganizationIdentityQuery query = call.getArgument(0);
            return R.ok(identity(query.accountId(), query.tenantId()));
        });
        OAuth2TokenGenerator<OAuth2Token> generator = context -> {
            generationRace.run();
            long epoch = ((Number) context.getAuthorization().getAttribute(AbsoluteTokenExpiry.ATTRIBUTE)).longValue();
            return new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "switch-access-" + computations.incrementAndGet(),
                    Instant.now().minusSeconds(1), Instant.ofEpochSecond(epoch), Set.of("system"));
        };
        var issuer = new OrganizationTokenIssuer(clients, generator, authorizations, new LedgerOnlineTokens(authorizations),
                AuthorizationServerSettings.builder().issuer("https://auth.example.test").build());
        switches = new LedgerSwitchIssuance(ledger, authorizations, verifier, iam, issuer);
        settings = new LedgerBffSettings(Map.of(appId, new LedgerBffSettings.App("client", domain)), 5, 600, 60, 120,
                compactWriter() ? Set.of(appId) : Set.of());
        bff = new LedgerBffTransactions(ledger, authorizations, switches, verifier, iam, settings);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "P3_REDIS_PORT", matches = "[0-9]+")
    void retiredProducerDrainsOnlyExistingWorkAndDoesNotAffectIdentity() {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("P3_REDIS_PORT")));
        factory.afterPropertiesSet();
        try {
            var redis = Mockito.spy(new StringRedisTemplate(factory));
            var codec = new LedgerAuthorizationCodec(new InMemoryRegisteredClientRepository(client));
            var projections = new LedgerProjections(ledger, authorizations, codec, redis, INCARNATION);
            var worker = new LedgerReconciler(ledger, authorizations, bff, codec, null, null, projections);
            assertThrows(IllegalArgumentException.class, () -> new LedgerProperties().setProjectionWritesEnabled(true));
            var baselineKeys = exerciseIdentity();
            assertEquals(0, projectionCount("PENDING"));
            ledger.transaction(tx -> {
                for (var id : jdbc.queryForList("SELECT id FROM auth_security_session", String.class)) {
                    var session = tx.read(LedgerTable.SESSION, id, true).orElseThrow();
                    legacyProjection(tx, session.fields().get(LedgerField.ROOT_ID), id);
                }
                return null;
            });
            int pending = projectionCount("PENDING");
            assertEquals(baselineKeys.size(), pending);
            worker.reconcileProjections();
            assertEquals(0, projectionCount("PENDING"));
            assertEquals(0, projectionCount("RUNNING"));
            assertEquals(pending, projectionCount("DONE"));
            long writes = projectionWrites(redis);
            assertEquals(pending, writes);
            baselineKeys.forEach(key -> assertTrue(redis.hasKey(key)));

            newBinding();
            var disabledKeys = exerciseIdentity();
            worker.reconcileProjections();
            assertEquals(pending, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM auth_security_outbox WHERE outbox_channel='PROJECTION'", Integer.class));
            assertEquals(writes, projectionWrites(redis));
            disabledKeys.forEach(key -> assertFalse(redis.hasKey(key)));
            System.out.printf("projection baseline rows=%d writes=%d, disabled rows=0 writes=0%n", pending, writes);
        } finally {
            factory.destroy();
        }
    }

    private List<String> exerciseIdentity() {
        var first = login("2", "1");
        var next = finish(prepareSwitch(first, "3"));
        assertTrue(authorizations.resolveAccessToken(next.getAccessToken(), next.getSid()).isPresent());
        assertTrue(authorizations.resolveAccessToken(first.getAccessToken(), first.getSid()).isEmpty());
        assertTrue(logout(next).isAccepted());
        assertNull(readCookie(next));
        assertTrue(authorizations.resolveAccessToken(next.getAccessToken(), next.getSid()).isEmpty());
        String prefix = LedgerProjections.KEY_PREFIX + "{" + first.getAppId() + "}:projection:" + INCARNATION + ":";
        return List.of(prefix + first.getTransactionId(), prefix + next.getTransactionId());
    }

    private int projectionCount(String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox WHERE outbox_channel='PROJECTION' AND status=?",
                Integer.class, status);
    }

    private long projectionWrites(StringRedisTemplate redis) {
        return Mockito.mockingDetails(redis).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("execute") && call.getArgument(0) instanceof RedisScript<?>)
                .count();
    }

    @Test
    void reconnectPreservesCookieButRestoredIncarnationRequiresNewLogin() {
        var original = login("2", "1");
        ledger = store(INCARNATION, true);
        connectBff();
        assertEquals(original.getSid(), readCookie(original).getSid());
        assertTrue(authorizations.resolveAccessToken(original.getAccessToken(), original.getSid()).isPresent());

        var old = ledger;
        ledger = store(UUID.randomUUID().toString(), true);
        ledger.prepareRestoredIncarnation(INCARNATION);
        assertThrows(org.springframework.dao.DataAccessException.class, () -> old.transaction(tx -> null));
        ledger.promotePrepared();
        connectBff();
        assertNull(readCookie(original));
        assertTrue(authorizations.resolveAccessToken(original.getAccessToken(), original.getSid()).isEmpty());
        newBinding();
        var fresh = login("2", "1");
        assertNotNull(readCookie(fresh));
        assertTrue(authorizations.resolveAccessToken(fresh.getAccessToken(), fresh.getSid()).isPresent());
        assertTrue(logout(fresh).isAccepted());
        assertNull(readCookie(fresh));
        assertTrue(authorizations.resolveAccessToken(fresh.getAccessToken(), fresh.getSid()).isEmpty());
    }

    @Test
    void loginAndAToBToAKeepOneRootAndOriginalDeadline() {
        BffSession a = login("2", "1");
        BffSession b = finish(prepareSwitch(a, "3"));
        BffSession again = finish(prepareSwitch(b, "2"));
        assertNotEquals(a.getSid(), b.getSid()); assertNotEquals(a.getSid(), again.getSid());
        assertEquals(a.getRootId(), b.getRootId()); assertEquals(a.getRootId(), again.getRootId());
        assertEquals(a.getExpiresAt(), b.getExpiresAt()); assertEquals(a.getExpiresAt(), again.getExpiresAt());
        assertEquals(2, again.getGeneration());
        assertNull(readCookie(a)); assertNull(readCookie(b)); assertNotNull(readCookie(again));
        assertEquals(List.of(21L), authorizations.session(again.getSid()).orElseThrow().getDeptIds());
    }

    @Test
    void bffAccessRequiresDeliveryAndStopsAtRevocation() {
        var session = finish(prepareLogin("2", "1", null));
        var token = session.getAccessToken();
        var sid = session.getSid();
        assertFalse(bff.isRegisteredSession(authorizations.resolveAccessToken(token, sid).orElseThrow()));

        var confirm = command(BffLedgerAction.CONFIRM);
        confirm.setSession(session);
        assertTrue(bff.execute(confirm).isAccepted());
        assertTrue(bff.isRegisteredSession(authorizations.resolveAccessToken(token, sid).orElseThrow()));

        authorizations.revoke(sid);
        assertTrue(authorizations.resolveAccessToken(token, sid).isEmpty());
    }

    @Test
    void actualTokenMustBelongToSameCookieRootAppAndGeneration() {
        var session = login("2", "1");
        var app = session.getAppId();
        var root = session.getRootId();
        var operation = session.getTransactionId();
        long generation = session.getGeneration();
        ledger.transaction(tx -> {
            Instant deadline = tx.now().plusSeconds(60);
            String digest = tx.digest("bff-binding:" + app, session.getBindingId());
            assertTrue(authorizations.currentBff(tx, session, digest, deadline).isPresent());
            session.setRootId(random());
            assertTrue(authorizations.currentBff(tx, session, digest, deadline).isEmpty());
            session.setRootId(root);
            session.setAppId("another-app");
            assertTrue(authorizations.currentBff(tx, session, digest, deadline).isEmpty());
            session.setAppId(app);
            session.setGeneration(generation + 1);
            assertTrue(authorizations.currentBff(tx, session, digest, deadline).isEmpty());
            session.setGeneration(generation);
            session.setTransactionId(random());
            assertTrue(authorizations.currentBff(tx, session, digest, deadline).isEmpty());
            session.setTransactionId(operation);
            assertTrue(authorizations.currentBff(tx, session, random(), deadline).isEmpty());
            assertTrue(authorizations.currentBff(tx, session, digest, tx.now()).isEmpty());
            assertTrue(authorizations.currentBff(tx, session, digest, null).isEmpty());
            return null;
        });
    }

    @Test
    void expiredCookieCannotRelayALiveAccessToken() {
        var session = login("2", "1");
        expire(LedgerTable.TOKEN, ledger.digest("bff-cookie:" + session.getAppId(), session.getSessionId()));
        assertNull(readCookie(session));
    }

    @Test
    void expiredBrowserBindingCannotRelayALiveAccessToken() {
        var session = login("2", "1");
        expire(LedgerTable.BINDING, ledger.digest("bff-binding:" + session.getAppId(), session.getBindingId()));
        assertNull(readCookie(session));
    }

    private void expire(LedgerTable table, String id) {
        ledger.transaction(tx -> {
            var row = tx.read(table, id, true).orElseThrow();
            assertTrue(tx.compareAndSet(table, row.version(), new LedgerEntry(row.id(), row.version() + 1,
                    tx.now().minusSeconds(1), row.payload(), row.fields())));
            return null;
        });
    }

    @Test
    void fileSessionCannotDeliverOrChangeTheCurrentGeneration() {
        String device = random();
        var current = finish(prepareLogin("2","1",null,device));
        var pending = fileRequest(current,device,current.getTransactionId());
        assertThrows(BizException.class, () -> fileRead(pending));
        assertThrows(BizException.class, () -> fileRead(pending));
        var confirm = command(BffLedgerAction.CONFIRM);
        confirm.setDeviceFingerprint(device);
        confirm.setSession(current);
        assertTrue(bff.execute(confirm).isAccepted());
        var before = ledger.transaction(tx -> tx.read(LedgerTable.CONTEXT,current.getRootId(),false).orElseThrow());
        var answer = fileRead(pending);
        assertEquals(current.getSid(), answer.sid());
        assertEquals(current.getAccessToken(), answer.accessToken());
        assertEquals(current.getTransactionId(), answer.contextVersion());
        assertEquals(Long.toString(current.getGeneration()), answer.sessionGeneration());
        assertFalse(answer.deadline().isAfter(Instant.ofEpochSecond(current.getExpiresAt())));
        assertEquals(before, ledger.transaction(tx -> tx.read(LedgerTable.CONTEXT,current.getRootId(),false).orElseThrow()));
        assertThrows(BizException.class, () -> fileRead(fileRequest(current,random(),current.getTransactionId())));
        assertEquals(BffErrorCode.CONTEXT_CHANGED.getCode(),
                assertThrows(BizException.class, () -> fileRead(fileRequest(current,device,random()))).getCode());
        authorizations.revoke(current.getSid());
        assertThrows(BizException.class, () -> fileRead(pending));
    }

    @Test
    void fileReadNeverDeliversExpiredPendingSession() {
        String device = random();
        var pending = finish(prepareLogin("2", "1", null, device));
        ledger.transaction(tx -> {
            var root = tx.read(LedgerTable.CONTEXT, pending.getRootId(), true).orElseThrow();
            var codec = new LedgerContextCodec();
            var data = codec.decode(root.payload());
            assertNull(data.getDeliveredAt());
            data.setRecoveryExpiresAt(tx.now().minusSeconds(1));
            assertTrue(tx.compareAndSet(LedgerTable.CONTEXT, root.version(), new LedgerEntry(root.id(), root.version() + 1,
                    root.expiresAt(), codec.encode(data), root.fields())));
            return null;
        });
        assertThrows(BizException.class, () -> fileRead(fileRequest(pending, device, pending.getTransactionId())));
        assertNull(ledger.transaction(tx -> new LedgerContextCodec().decode(
                tx.read(LedgerTable.CONTEXT, pending.getRootId(), false).orElseThrow().payload()).getDeliveredAt()));
    }

    @Test
    void racingFileReadCannotReviveOldOrganization() throws Exception {
        String device = random();
        var original = finish(prepareLogin("2", "1", null, device));
        var old = fileRequest(original, device, original.getTransactionId());
        var confirm = command(BffLedgerAction.CONFIRM);
        confirm.setSession(original);
        confirm.setDeviceFingerprint(device);
        assertTrue(bff.execute(confirm).isAccepted());
        assertEquals("2", fileRead(old).tenantId());
        var change = prepareSwitch(original, "3");
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var reading = workers.submit(() -> {
                assertTrue(start.await(10, TimeUnit.SECONDS));
                try { return fileRead(old); }
                catch (BizException rejected) {
                    assertEquals(BffErrorCode.TOKEN_INVALID.getCode(), rejected.getCode());
                    return null;
                }
            });
            var switching = workers.submit(() -> {
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return finish(change);
            });
            start.countDown();
            var result = reading.get(15, TimeUnit.SECONDS);
            var next = switching.get(15, TimeUnit.SECONDS);
            if (result != null) {
                assertEquals(original.getSid(), result.sid());
                assertEquals("2", result.tenantId());
            }
            assertThrows(BizException.class, () -> fileRead(old));
            var current = fileRequest(next, device, next.getTransactionId());
            assertThrows(BizException.class, () -> fileRead(current));
            confirm.setSession(next);
            assertTrue(bff.execute(confirm).isAccepted());
            assertEquals("3", fileRead(current).tenantId());
            var logout = command(BffLedgerAction.LOGOUT);
            logout.setDeviceFingerprint(device);
            logout.setContextVersion(next.getTransactionId());
            assertTrue(bff.execute(logout).isAccepted());
            assertThrows(BizException.class, () -> fileRead(current));
        }
    }

    FileSession.Request fileRequest(BffSession value,String device,String version) {
        return new FileSession.Request(UUID.randomUUID().toString(), BffConstants.APP_TENANT, "https://example.test",
                "GET", "/api/file/v1/operations/123", null, value.getSessionId(),version,"127.0.0.1","lab",device);
    }

    FileSession.Result fileRead(FileSession.Request request) {
        return bff.fileSession(request,(token,online) -> new AuthorityIdentity(online.getSid(), online.getUserId(),
                online.getTenantId(), online.getClientId(),null,null,online.getUserType(),null,
                null,null,online.getIssuedAt(),online.getExpiresAt(),online.getSessionBinding()));
    }

    @Test
    void relayVerifiesActualCredentialAndRechecksLogout() {
        var original = login("2", "1");
        var command = command(BffLedgerAction.READ_SESSION);
        command.setId(original.getSessionId());
        var result = bff.relay(command, (token, online) -> {
            assertEquals(original.getAccessToken(), token);
            assertEquals(original.getSid(), online.getSid());
            return new com.ingot.framework.commons.model.bff.AuthorityIdentity(online.getSid(),
                    online.getUserId(), online.getTenantId(), online.getClientId(), null, null, null, null,
                    null, null, online.getIssuedAt(), online.getExpiresAt());
        });
        assertEquals(original.getSid(), result.getRelayIdentity().sid());
        assertNull(bff.execute(command).getRelayIdentity());
        logout(original);
        assertNull(bff.relay(command, (token, online) -> fail("revoked")).getSession());
    }

    @Test
    void unknownIssuedLoginCompletesOriginalCandidateWithoutIssuingAgain() {
        var pending = unknownLogin();
        bff.completeCandidate(pending.transaction().getTransactionId());
        var result = readCookie(pending.session());
        assertNotNull(result); assertEquals(pending.session().getSid(), result.getSid());
        assertEquals(pending.session().getAccessToken(), result.getAccessToken());
        assertEquals(pending.session().getExpiresAt(), result.getExpiresAt());
        bff.completeCandidate(pending.transaction().getTransactionId());
        assertEquals(result.getSessionId(), readCookie(result).getSessionId());
    }

    @Test
    void logoutCancelsUnknownIssuedLoginBeforeBackgroundCompletion() {
        var pending = unknownLogin();
        assertTrue(bff.execute(command(BffLedgerAction.LOGOUT)).isAccepted());
        bff.completeCandidate(pending.transaction().getTransactionId());
        assertNull(readCookie(pending.session()));
        assertTrue(authorizations.resolveAccessToken(pending.session().getAccessToken(), pending.session().getSid()).isEmpty());
    }

    @Test
    void registeredBffDeadlineCapsLaterTokenExchange() {
        Instant registeredDeadline = Instant.ofEpochSecond(Instant.now().plusSeconds(60).getEpochSecond());
        BffSession result = login("2", "1", registeredDeadline);
        assertEquals(registeredDeadline.getEpochSecond(), result.getExpiresAt());
        assertEquals(registeredDeadline, authorizations.findById(result.getSid()).getAccessToken().getToken().getExpiresAt());
    }

    @Test
    void completedRetryAndNewNodeRecoverSameCookieWithoutIssuingAgain() {
        BffSession a = login("2", "1");
        var pending = prepareSwitch(a, "3");
        BffSession first = finish(pending);
        var retry = command(BffLedgerAction.COMMIT); retry.setTransaction(pending.transaction()); retry.setId(pending.transaction().getTransactionId()); retry.setSession(pending.session());
        BffSession replay = bff.execute(retry).getSession();
        assertEquals(first.getSessionId(), replay.getSessionId()); assertEquals(first.getSid(), replay.getSid());
        assertEquals(first.getExpiresAt(), replay.getExpiresAt()); assertEquals(1, computations.get());
        assertTrue(authorizations.resolveAccessToken(a.getAccessToken(), a.getSid()).isEmpty());
    }

    @Test
    void simultaneousSameOperationCommitsReturnCanonicalResultAfterWaitingForBinding() throws Exception {
        var source = login("2", "1"); var pending = prepareSwitch(source, "3");
        var bothBeforeBinding = new CountDownLatch(2);
        var reads = ThreadLocal.withInitial(() -> 0);
        var gated = spy(ledger);
        doAnswer(call -> {
            Object result = call.callRealMethod(); int count = reads.get() + 1; reads.set(count);
            // 第一次为事务外preflight，第二次为进入提交事务后的原快照；均在范围/绑定锁之前。
            if (count == 2) { bothBeforeBinding.countDown(); assertTrue(bothBeforeBinding.await(5, TimeUnit.SECONDS)); }
            return result;
        }).when(gated).read(eq(LedgerTable.OPERATION), eq(pending.transaction().getTransactionId()), eq(false));
        bff = new LedgerBffTransactions(gated, authorizations, switches, verifier, iam, settings);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> finish(pending)); var second = workers.submit(() -> finish(pending));
            BffSession one = first.get(15, TimeUnit.SECONDS); BffSession two = second.get(15, TimeUnit.SECONDS);
            assertEquals(one.getSessionId(), two.getSessionId()); assertEquals(one.getSid(), two.getSid());
            assertEquals(one.getAccessToken(), two.getAccessToken()); assertEquals(1, one.getGeneration());
        }
        assertEquals(1, computations.get());
    }

    @Test
    void candidateCompletedDuringPreflightUsesSameLiveResultInsteadOfRetiredSource() {
        var source = login("2", "1"); var pending = prepareSwitch(source, "3");
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(call -> {
            TenantSessionProof proof = call.getArgument(0);
            if (first.compareAndSet(true, false)) bff.completeCandidate(pending.transaction().getTransactionId());
            return authorizations.resolveAccessToken(proof.accessToken(), proof.sid())
                    .orElseThrow(() -> new BizException(BffErrorCode.TOKEN_INVALID));
        }).when(verifier).verify(any());
        var result = finish(pending);
        assertEquals(pending.session().getSid(), result.getSid());
        assertEquals(pending.session().getAccessToken(), result.getAccessToken());
        assertNotNull(readCookie(result)); assertNull(readCookie(source)); assertEquals(1, computations.get());
    }

    @Test
    void candidateCompletedThenLoggedOutDuringPreflightCannotBeRecovered() {
        var source = login("2", "1"); var pending = prepareSwitch(source, "3");
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(call -> {
            TenantSessionProof proof = call.getArgument(0);
            if (first.compareAndSet(true, false)) {
                bff.completeCandidate(pending.transaction().getTransactionId());
                var committed = readCookie(pending.session()); assertNotNull(committed); logout(committed);
            }
            return authorizations.resolveAccessToken(proof.accessToken(), proof.sid())
                    .orElseThrow(() -> new BizException(BffErrorCode.TOKEN_INVALID));
        }).when(verifier).verify(any());
        var rejected = assertThrows(BizException.class, () -> finish(pending));
        assertTrue(Set.of(BffErrorCode.RESULT_UNAVAILABLE.getCode(), BffErrorCode.BINDING_MISMATCH.getCode()).contains(rejected.getCode()));
        assertNull(readCookie(source)); assertNull(readCookie(pending.session())); assertEquals(1, computations.get());
    }

    @Test
    void twoSwitchesFromOneGenerationHaveOnlyOneWinner() throws Exception {
        BffSession a = login("2", "1");
        var first = prepareSwitch(a, "3"); var second = prepareSwitch(a, "4");
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var one = workers.submit(() -> competingFinish(start, first));
            var two = workers.submit(() -> competingFinish(start, second));
            start.countDown();
            assertNotEquals(one.get(15, TimeUnit.SECONDS), two.get(15, TimeUnit.SECONDS));
        }
        assertEquals(1, List.of(first, second).stream().filter(item -> authorizations.resolveAccessToken(item.session().getAccessToken(), item.session().getSid()).isPresent()).count());
        assertNull(readCookie(a));
    }

    @Test
    void sourceReplacedWhileAnotherCandidateSignsIsConflictAndNeverCreatesLiveIdentity() {
        BffSession source = login("2", "1");
        var winning = prepareSwitch(source, "3");
        generationRace = () -> {
            generationRace = () -> { };
            finish(winning);
        };
        var failure = assertThrows(OAuth2AuthenticationException.class, () -> prepareSwitch(source, "4"));
        assertEquals(OAuth2ErrorCodes.INVALID_GRANT, failure.getError().getErrorCode());
        var api = new com.ingot.cloud.auth.web.inner.InnerOrganizationSessionAPI(
                mock(OrganizationSessionService.class), mock(AuthorityServiceVerifier.class));
        assertEquals(409, api.failure(failure).getStatusCode().value());
        assertNull(readCookie(source));
        assertNotNull(readCookie(winning.session()));
        assertEquals(1, authorizations.sessions(3L, "client", 1L).size());
        assertTrue(authorizations.sessions(4L, "client", 1L).isEmpty());
        assertEquals(2, computations.get());
    }

    @Test
    void logoutRacingSwitchClosesSourceAndResult() throws Exception {
        BffSession a = login("2", "1"); var pending = prepareSwitch(a, "3");
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var commit = workers.submit(() -> competingFinish(start, pending));
            var logout = workers.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); return logout(a); });
            start.countDown(); commit.get(15, TimeUnit.SECONDS); assertTrue(logout.get(15, TimeUnit.SECONDS).isAccepted());
        }
        assertNull(readCookie(a));
        assertTrue(authorizations.resolveAccessToken(pending.session().getAccessToken(), pending.session().getSid()).isEmpty());
    }

    @Test
    void oldLogoutDoesNotRevokeOrClearNewLogin() {
        BffSession a = login("2", "1");
        BffSession fresh = login("3", "2");
        var response = logout(a);
        assertFalse(response.isClearCookies());
        assertNotNull(readCookie(fresh));
        assertTrue(authorizations.resolveAccessToken(fresh.getAccessToken(), fresh.getSid()).isPresent());
    }

    @Test
    void deliveredCookieSurvivesRecoveryWindowButUndeliveredOneDoesNot() {
        BffSession a = login("2", "1");
        BffSession b = finish(prepareSwitch(a, "3"));
        ledger.transaction(tx -> {
            var root = tx.read(LedgerTable.CONTEXT, b.getRootId(), true).orElseThrow();
            var data = new LedgerContextCodec().decode(root.payload()); data.setRecoveryExpiresAt(tx.now().minusSeconds(1));
            assertTrue(tx.compareAndSet(LedgerTable.CONTEXT, root.version(), new LedgerEntry(root.id(), root.version() + 1,
                    root.expiresAt(), new LedgerContextCodec().encode(data), root.fields()))); return null;
        });
        assertNull(readCookie(b)); assertTrue(authorizations.resolveAccessToken(b.getAccessToken(), b.getSid()).isEmpty());
    }

    @Test
    void stoppingNewSwitchesDoesNotDisableExistingIdentityOrPreparedResult() {
        var source = login("2", "1"); var pending = prepareSwitch(source, "3");
        ledger.allowOrganizationSwitch(false);
        assertNotNull(readCookie(source));
        var adopted = finish(pending); assertNotNull(readCookie(adopted));
        var rejected = assertThrows(BizException.class, () -> prepareSwitch(adopted, "4"));
        assertEquals(BffErrorCode.ORGANIZATION_SWITCH_DISABLED.getCode(), rejected.getCode());
        assertNotNull(readCookie(adopted));
    }

    @Test
    void recoveryRevalidatesCredentialFenceWhileOrdinaryTenantAccessKeepsItsScope() {
        var current = login("2", "1");
        assertEquals(current.getSessionId(), recover(current).getSessionId());
        ledger.transaction(tx -> { LedgerCredentialAdmission.invalidateCredentials(tx, 1L); return null; });
        assertNotNull(readCookie(current));
        assertEquals(BffErrorCode.TOKEN_INVALID.getCode(), assertThrows(BizException.class, () -> recover(current)).getCode());
    }

    @Test
    void recoveryCannotFallBackToMissingCredentialProofEvenForAnOtherwiseReadableSession() {
        var current = login("2", "1");
        ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.SESSION, current.getSid(), true).orElseThrow();
            var codec = new LedgerAuthorizationCodec(new InMemoryRegisteredClientRepository(client)); var state = codec.decode(row.payload());
            var noProof = OAuth2Authorization.from(state.authorization()).attributes(attributes -> attributes.remove(LedgerCredentialAdmission.PROOF_ATTRIBUTE)).build();
            assertTrue(tx.compareAndSet(LedgerTable.SESSION, row.version(), new LedgerEntry(row.id(), row.version() + 1,
                    row.expiresAt(), codec.encode(noProof, state.online()), row.fields()))); return null;
        });
        assertNotNull(readCookie(current));
        assertEquals(BffErrorCode.TOKEN_INVALID.getCode(), assertThrows(BizException.class, () -> recover(current)).getCode());
    }

    @Test
    void recoveryFenceIsRecheckedAfterAccountRpcAndAccountFailureNeverBecomesIdentity() {
        var current = login("2", "1");
        when(iam.recoveryAccount(any())).thenReturn(R.error(IamReasonCode.IDENTITY_INVALID));
        assertEquals(BffErrorCode.TOKEN_INVALID.getCode(), assertThrows(BizException.class, () -> recover(current)).getCode());
        when(iam.recoveryAccount(any())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("fixture"));
        assertThrows(org.springframework.dao.DataAccessException.class, () -> recover(current));
        doAnswer(call -> {
            ledger.transaction(tx -> { LedgerCredentialAdmission.invalidateCredentials(tx, 1L); return null; });
            return R.ok(true);
        }).when(iam).recoveryAccount(any());
        assertEquals(BffErrorCode.TOKEN_INVALID.getCode(), assertThrows(BizException.class, () -> recover(current)).getCode());
        assertNotNull(readCookie(current));
    }

    @Test
    void organizationRecoveryRechecksCredentialEpochAfterIamWithoutRevokingOtherTenantAccess() {
        var current = finish(prepareSwitch(login("2", "1"), "3"));
        assertEquals(current.getSessionId(), recover(current).getSessionId());
        int sessions = jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_session", Integer.class);
        doAnswer(call -> {
            var query = (RecoveryAccountQuery) call.getArgument(0);
            assertFalse(query.initialCredentialLogin());
            ledger.transaction(tx -> { LedgerCredentialAdmission.invalidateCredentials(tx, 1L); return null; });
            return R.ok(true);
        }).when(iam).recoveryAccount(any());
        assertEquals(BffErrorCode.TOKEN_INVALID.getCode(), assertThrows(BizException.class, () -> recover(current)).getCode());
        assertNotNull(readCookie(current));
        assertTrue(authorizations.resolveAccessToken(current.getAccessToken(), current.getSid()).isPresent());
        assertEquals(sessions, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_session", Integer.class));
    }

    @Test
    void organizationRecoveryPreservesDeadlineAndNeverBypassesAccountOrDependencyFailure() {
        var current = finish(prepareSwitch(login("2", "1"), "3"));
        var recovered = recover(current);
        assertEquals(current.getSid(), recovered.getSid()); assertEquals(current.getExpiresAt(), recovered.getExpiresAt());
        when(iam.recoveryAccount(any())).thenReturn(R.ok(false));
        assertThrows(BizException.class, () -> recover(current));
        when(iam.recoveryAccount(any())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("fixture"));
        assertThrows(org.springframework.dao.DataAccessException.class, () -> recover(current));
        assertNotNull(readCookie(current));
    }

    @Test
    void recoveryDoesNotExtendDeadlineAndRejectsWindowOrCookieMismatch() {
        var current = login("2", "1"); var recovered = recover(current);
        assertEquals(current.getSid(), recovered.getSid()); assertEquals(current.getExpiresAt(), recovered.getExpiresAt());
        var wrong = recoveryCommand(current); wrong.setId(random());
        assertThrows(BizException.class, () -> bff.execute(wrong));
        ledger.transaction(tx -> {
            var op = tx.read(LedgerTable.OPERATION, current.getTransactionId(), true).orElseThrow();
            var fields = new EnumMap<LedgerField, String>(LedgerField.class); fields.putAll(op.fields());
            fields.put(LedgerField.RECOVERY_EXPIRES_AT, tx.now().minusSeconds(1).toString());
            assertTrue(tx.compareAndSet(LedgerTable.OPERATION, op.version(), new LedgerEntry(op.id(), op.version() + 1, op.expiresAt(), op.payload(), fields))); return null;
        });
        assertNotNull(readCookie(current));
        assertEquals(BffErrorCode.TRANSACTION_EXPIRED.getCode(), assertThrows(BizException.class, () -> recover(current)).getCode());
    }

    @Test
    void originalCommitAfterReconcilerCompletionCannotRedeliverInvalidatedCredentials() {
        var pending = prepareLogin("2", "1", null);
        var codec = new LedgerBffCodec();
        var value = codec.decode(codec.encode(pending.transaction()), LoginTransaction.class);
        var transition = command(BffLedgerAction.TRANSITION); transition.setId(value.getTransactionId());
        transition.setExpectedVersion(value.getVersion()); transition.setExpectedStage(value.getStage());
        value.setVersion(value.getVersion() + 1); value.setStage(BffLoginStage.COMMITTING);
        transition.setTransaction(value); transition.setSession(pending.session()); bff.execute(transition);
        bff.completeCandidate(value.getTransactionId());
        ledger.transaction(tx -> { LedgerCredentialAdmission.invalidateCredentials(tx, 1L); return null; });
        assertNotNull(readCookie(pending.session()));
        assertEquals(BffErrorCode.TOKEN_INVALID.getCode(), assertThrows(BizException.class, () -> recover(pending.session())).getCode());
        for (var action : completedDeliveryActions()) {
            var late = completedRequest(action, pending.session());
            assertEquals(BffErrorCode.TOKEN_INVALID.getCode(), assertThrows(BizException.class, () -> bff.execute(late)).getCode());
        }
    }

    @Test
    void allCompletedDeliveryExitsReturnSameLiveResultAndKeepDeadline() {
        var current = login("2", "1");
        for (var action : completedDeliveryActions()) {
            var replay = bff.execute(completedRequest(action, current)).getSession();
            assertEquals(current.getSessionId(), replay.getSessionId()); assertEquals(current.getSid(), replay.getSid());
            assertEquals(current.getAccessToken(), replay.getAccessToken()); assertEquals(current.getExpiresAt(), replay.getExpiresAt());
        }
        assertEquals(0, computations.get());
    }

    @Test
    void completedDeliveryCannotBypassAccountRejectionOrDependencyFailure() {
        var current = login("2", "1");
        when(iam.recoveryAccount(any())).thenReturn(R.error(IamReasonCode.IDENTITY_INVALID));
        for (var action : completedDeliveryActions())
            assertEquals(BffErrorCode.TOKEN_INVALID.getCode(), assertThrows(BizException.class, () -> bff.execute(completedRequest(action, current))).getCode());
        when(iam.recoveryAccount(any())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("fixture"));
        for (var action : completedDeliveryActions())
            assertThrows(org.springframework.dao.DataAccessException.class, () -> bff.execute(completedRequest(action, current)));
        assertNotNull(readCookie(current));
    }

    @Test
    void completedDeliveryRechecksCredentialFenceAfterAccountRpcOutsideLocks() {
        var current = login("2", "1");
        doAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            ledger.transaction(tx -> { LedgerCredentialAdmission.invalidateCredentials(tx, 1L); return null; });
            return R.ok(true);
        }).when(iam).recoveryAccount(any());
        assertEquals(BffErrorCode.TOKEN_INVALID.getCode(), assertThrows(BizException.class,
                () -> bff.execute(completedRequest(BffLedgerAction.COMMIT, current))).getCode());
        assertNotNull(readCookie(current));
    }

    @Test
    void completedFallbackAfterPreflightFailureStillChecksCredentialFence() {
        var source = login("2", "1"); var pending = prepareSwitch(source, "3");
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(call -> {
            if (first.compareAndSet(true, false)) {
                bff.completeCandidate(pending.transaction().getTransactionId());
                ledger.transaction(tx -> { LedgerCredentialAdmission.invalidateCredentials(tx, 1L); return null; });
                throw new BizException(BffErrorCode.TOKEN_INVALID);
            }
            TenantSessionProof proof = call.getArgument(0);
            return authorizations.resolveAccessToken(proof.accessToken(), proof.sid()).orElseThrow(() -> new BizException(BffErrorCode.TOKEN_INVALID));
        }).when(verifier).verify(any());
        assertEquals(BffErrorCode.TOKEN_INVALID.getCode(), assertThrows(BizException.class, () -> finish(pending)).getCode());
        assertNotNull(readCookie(pending.session())); assertEquals(1, computations.get());
    }

    @Test
    void completedDeliveryCannotRedeliverAfterLogoutReplacementOrRecoveryWindow() {
        var old = login("2", "1"); var fresh = login("3", "1");
        for (var action : completedDeliveryActions()) assertThrows(BizException.class, () -> bff.execute(completedRequest(action, old)));
        ledger.transaction(tx -> {
            var op = tx.read(LedgerTable.OPERATION, fresh.getTransactionId(), true).orElseThrow();
            var fields = new EnumMap<LedgerField, String>(LedgerField.class); fields.putAll(op.fields());
            fields.put(LedgerField.RECOVERY_EXPIRES_AT, tx.now().minusSeconds(1).toString());
            assertTrue(tx.compareAndSet(LedgerTable.OPERATION, op.version(), new LedgerEntry(op.id(), op.version() + 1, op.expiresAt(), op.payload(), fields))); return null;
        });
        for (var action : completedDeliveryActions()) assertThrows(BizException.class, () -> bff.execute(completedRequest(action, fresh)));
        assertNotNull(readCookie(fresh));
        logout(fresh);
        for (var action : completedDeliveryActions()) assertThrows(BizException.class, () -> bff.execute(completedRequest(action, fresh)));
    }

    private List<BffLedgerAction> completedDeliveryActions() {
        return List.of(BffLedgerAction.COMMIT, BffLedgerAction.TRANSITION, BffLedgerAction.REGISTER_ISSUANCE);
    }

    private BffLedgerCommand completedRequest(BffLedgerAction action, BffSession current) {
        var request = command(action); request.setId(current.getTransactionId()); request.setSession(current);
        return request;
    }

    @Test
    void mismatchedBindingLogoutUsesOriginalCookieAndCancelsOriginalCandidates() {
        var current = login("2", "1"); var oldBinding = binding;
        var pendingSwitch = prepareSwitch(current, "3"); var pendingLogin = prepareLogin("4", "1", null);
        newBinding();
        assertNotNull(readCookie(current));
        var request = command(BffLedgerAction.LOGOUT); request.setContextVersion(current.getTransactionId()); request.setOldSessionId(current.getSessionId());
        assertTrue(bff.execute(request).isAccepted()); assertNull(readCookie(current));
        assertThrows(BizException.class, () -> finish(pendingSwitch));
        assertThrows(BizException.class, () -> finish(pendingLogin));
        bff.completeCandidate(pendingLogin.transaction().getTransactionId());
        assertTrue(authorizations.resolveAccessToken(pendingLogin.session().getAccessToken(), pendingLogin.session().getSid()).isEmpty());
        var prior = command(BffLedgerAction.FIND_BINDING); prior.setBindingId(oldBinding.getBindingId());
        assertNull(bff.execute(prior).getBinding());
        assertTrue(bff.execute(request).isAccepted());
    }

    @Test
    void mismatchedBindingCannotUsePublicOperationOrAnotherRootsCookieToRevoke() {
        var original = login("2", "1"); newBinding();
        var other = login("3", "2"); newBinding();
        var request = command(BffLedgerAction.LOGOUT); request.setContextVersion(original.getTransactionId());
        assertEquals(BffErrorCode.CONTEXT_CHANGED.getCode(), assertThrows(BizException.class, () -> bff.execute(request)).getCode());
        request.setOldSessionId(other.getSessionId());
        assertThrows(BizException.class, () -> bff.execute(request));
        assertNotNull(readCookie(original)); assertNotNull(readCookie(other));
    }

    @Test
    void mismatchedBindingOldCookieClosesOnlyOriginalRootAndPreservesNewLogin() {
        var original = login("2", "1"); newBinding(); var fresh = login("3", "2");
        var request = command(BffLedgerAction.LOGOUT); request.setContextVersion(original.getTransactionId()); request.setOldSessionId(original.getSessionId());
        assertTrue(bff.execute(request).isAccepted());
        assertNull(readCookie(original)); assertNotNull(readCookie(fresh));
        request.setOldSessionId(fresh.getSessionId());
        assertTrue(bff.execute(request).isAccepted()); assertNotNull(readCookie(fresh));
    }

    @Test
    void crossedBindingLogoutLocksInStableOrderAndOldRootCannotCancelNewRootOnSameBinding() throws Exception {
        var firstBinding = binding; var first = login("2", "1"); newBinding(); var secondBinding = binding; var second = login("3", "2");
        var one = command(BffLedgerAction.LOGOUT); one.setBindingId(firstBinding.getBindingId()); one.setContextVersion(second.getTransactionId()); one.setOldSessionId(second.getSessionId());
        var two = command(BffLedgerAction.LOGOUT); two.setBindingId(secondBinding.getBindingId()); two.setContextVersion(first.getTransactionId()); two.setOldSessionId(first.getSessionId());
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var x = workers.submit(() -> { start.await(); return bff.execute(one).isAccepted(); });
            var y = workers.submit(() -> { start.await(); return bff.execute(two).isAccepted(); });
            start.countDown(); assertTrue(x.get(10, TimeUnit.SECONDS)); assertTrue(y.get(10, TimeUnit.SECONDS));
        }
        assertNull(readCookie(first)); assertNull(readCookie(second));
        newBinding(); var original = login("2", "1"); var fresh = login("3", "1");
        var late = command(BffLedgerAction.LOGOUT); late.setContextVersion(original.getTransactionId()); late.setOldSessionId(original.getSessionId());
        assertTrue(bff.execute(late).isAccepted()); assertNotNull(readCookie(fresh));
        assertTrue(bff.execute(late).isAccepted()); assertNotNull(readCookie(fresh));
    }

    void newBinding() {
        binding = new AuthBinding(); binding.setAppId(appId); binding.setBindingId(random()); binding.setCsrfToken(random());
        var request = command(BffLedgerAction.CREATE_BINDING); request.setBinding(binding); assertTrue(bff.execute(request).isAccepted());
    }
    private BffLedgerCommand recoveryCommand(BffSession current) {
        var request = command(BffLedgerAction.getEnum("RECOVER_SESSION")); request.setId(current.getSessionId()); request.setContextVersion(current.getTransactionId());
        return request;
    }
    BffSession recover(BffSession current) { return bff.execute(recoveryCommand(current)).getSession(); }

    Prepared unknownLogin() {
        var pending = prepareLogin("2", "1", null); var value = pending.transaction();
        var transition = command(BffLedgerAction.TRANSITION); transition.setTransaction(value);
        transition.setExpectedVersion(value.getVersion()); transition.setExpectedStage(value.getStage());
        value.setVersion(value.getVersion() + 1); value.setStage(BffLoginStage.UNKNOWN);
        bff.execute(transition);
        return pending;
    }
    BffSession login(String tenant, String account) {
        return login(tenant, account, null);
    }
    BffSession login(String tenant, String account, Instant registeredDeadline) {
        var candidate = prepareLogin(tenant, account, registeredDeadline);
        BffSession accepted = finish(candidate);
        var confirm = command(BffLedgerAction.CONFIRM); confirm.setSession(accepted); assertTrue(bff.execute(confirm).isAccepted());
        return accepted;
    }
    Prepared prepareLogin(String tenant, String account, Instant registeredDeadline) {
        return prepareLogin(tenant,account,registeredDeadline,null);
    }

    @Test
    void abandonedLoginsRequireEnforcementAndDrainAcrossPages() {
        Instant start = Instant.now();
        for (int i = 0; i < 24; i++) {
            if (i > 0) newBinding();
            for (int j = 0; j < 5; j++) createLogin(start.plusSeconds(60));
        }
        var retention = freshRetention();
        var future = spy(ledger);
        doReturn(start.plusSeconds(366L * 86400)).when(future).now();
        var cleaner = new LedgerRetention(future, retention, bff);
        cleaner.clean();
        assertEquals(120, rows(LedgerTable.OPERATION));
        assertEquals(120, rows(LedgerTable.TOKEN));
        enableChainCleanup(retention);
        for (int i = 0; i < 6; i++) cleaner.clean();
        assertFalse(retention.paused());
        assertEquals(0, rows(LedgerTable.OPERATION));
        assertEquals(0, rows(LedgerTable.TOKEN));
        assertEquals(0, rows(LedgerTable.BINDING));
    }

    @Test
    void freshInstallKeepsSessionsUntilTheirReceiptsDrainAcrossAnnualBoundary() {
        for (int i = 0; i < 3; i++) {
            if (i > 0) newBinding();
            login("2", "1");
            var next = finish(prepareSwitch(login("2", "1"), "3"));
            var confirm = command(BffLedgerAction.CONFIRM);
            confirm.setId(next.getSessionId());
            assertTrue(bff.execute(confirm).isAccepted());
            assertTrue(logout(next).isAccepted());
        }
        var retention = freshRetention();
        var codec = new LedgerAuthorizationCodec(new InMemoryRegisteredClientRepository(client));
        var worker = new LedgerReconciler(ledger, authorizations, bff, codec, null,
                new LedgerAuditOutbox(event -> {}), null, retention);
        worker.reconcile();
        worker.reconcileAudit();
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox WHERE status <> 'DONE'", Integer.class));
        var start = Instant.now();
        // 仅推进回收依据的时间，实际主库、时钟偏差守卫、事务和版本检查均照常执行。
        var future = spy(ledger);
        var cleaner = new LedgerRetention(future, retention, bff);
        var before = inventory();
        assertEquals(List.of(3, 6, 9, 36, 9, 42), before);
        for (int day : new int[]{30, 90, 365}) {
            doReturn(start.plusSeconds(day * 86400L - 60)).when(future).now();
            cleaner.clean();
            assertFalse(retention.paused());
            assertEquals(before, inventory(), "day " + day);
        }
        doReturn(start.plusSeconds(366L * 86400)).when(future).now();
        if (compactWriter()) {
            var controls = new LedgerProperties();
            controls.setRecoveryErasureEnabled(true);
            new LedgerRecoveryErasure(future, bff, controls).sweep();
        }
        cleaner.clean();
        assertEquals(List.of(3, 6, 9, 36, 9, 0), inventory());
        cleaner.clean();
        assertFalse(retention.paused());
        assertEquals(List.of(0, 0, 0, 0, 0, 0), inventory());
        assertTrue(rows(LedgerTable.SCOPE) > 0);
    }

    @Tag(POOLED_SAMPLE)
    @ParameterizedTest
    @CsvSource({"12,0,97", "13,0,105", "1,23,101", "1,26,113"})
    void longBrowserHistoryReleasesOnlyAfterDeliveryAndRechecksEverySlice(int logins, int changes, int total) {
        var session = login("2", "1");
        for (int i = 1; i < logins; i++) session = login("2", "1");
        for (int i = 0; i < changes; i++) {
            session = finish(prepareSwitch(session, i % 2 == 0 ? "3" : "2"));
            var confirm = command(BffLedgerAction.CONFIRM);
            confirm.setId(session.getSessionId());
            assertTrue(bff.execute(confirm).isAccepted());
        }
        assertTrue(logout(session).isAccepted());
        var retention = freshRetention();
        var future = spy(ledger);
        var clock = Instant.now().plusSeconds(410L * 86400);
        doReturn(clock).when(future).now();
        var cleaner = new LedgerRetention(future, retention, bff);
        assertEquals(total, identityRows());
        var before = inventory();
        cleaner.clean();
        assertEquals(before, inventory());
        var worker = new LedgerReconciler(ledger, authorizations, bff,
                new LedgerAuthorizationCodec(new InMemoryRegisteredClientRepository(client)), null,
                new LedgerAuditOutbox(event -> {}), null, retention);
        for (int i = 0; i < 5; i++) {
            worker.reconcile();
            worker.reconcileAudit();
            if (jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox WHERE status <> 'DONE'", Integer.class) == 0) break;
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox WHERE status <> 'DONE'", Integer.class));
        if (compactWriter()) {
            var controls = new LedgerProperties();
            controls.setRecoveryErasureEnabled(true);
            new LedgerRecoveryErasure(future, bff, controls).sweep();
        }
        int tasks = rows(LedgerTable.OUTBOX);
        clearInvocations(future);
        cleaner.clean();
        assertFalse(retention.paused());
        assertEquals(total, identityRows());
        assertEquals(Math.max(0, tasks - 100), rows(LedgerTable.OUTBOX));
        // 多条完成证明共用一次整组核验。单个任务不应再次遍历每条会话。
        long queries = mockingDetails(future).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("retentionLinks")).count();
        assertTrue(queries > 0 && queries <= 100, "关联锁读次数 " + queries);
        System.out.printf("retention rows=%d tasks=%d linkQueries=%d%n", total, tasks, queries);
        for (int round = 0; round < 5 && identityRows() > 0; round++) {
            int previous = identityRows();
            new LedgerRetention(future, retention, bff).clean();
            assertFalse(retention.paused());
            assertTrue(previous - identityRows() <= 100);
        }
        assertEquals(List.of(0, 0, 0, 0, 0, 0), inventory());
        assertTrue(rows(LedgerTable.SCOPE) > 0);
    }

    private int identityRows() {
        return inventory().stream().limit(5).mapToInt(Integer::intValue).sum();
    }

    private SecurityRetentionProperties freshRetention() {
        var retention = new SecurityRetentionProperties();
        retention.setProofWritesEnabled(true);
        retention.setConfirmationEnabled(true);
        retention.afterPropertiesSet();
        return retention;
    }

    private List<Integer> inventory() {
        return List.of(LedgerTable.BINDING, LedgerTable.CONTEXT, LedgerTable.SESSION, LedgerTable.TOKEN,
                LedgerTable.OPERATION, LedgerTable.OUTBOX).stream().map(this::rows).toList();
    }

    private int rows(LedgerTable table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table.getValue(), Integer.class);
    }

    @Test
    void onlyEnforcedCleanupClosesProvenAbandonedLoginBeforeDeletingTheChain() {
        var stale = createLogin(Instant.now().minusSeconds(10 * 86400L));
        var id = stale.getTransactionId();
        String bindingId = ledger.digest("bff-binding:" + appId, binding.getBindingId());
        String state = ledger.digest(LedgerTokenKind.BFF_STATE.getValue(), stale.getState());
        var retention = new SecurityRetentionProperties();
        retention.setMode(SecurityRetentionProperties.Mode.OBSERVE);
        var cleaner = new LedgerRetention(ledger, retention, bff);
        cleaner.clean();
        assertEquals(BffLoginStage.LOGIN.getValue(), loginStage(id));
        enableChainCleanup(retention);
        cleaner.clean();
        assertEquals(BffLoginStage.EXPIRED.getValue(), loginStage(id));
        ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.BINDING, bindingId, true).orElseThrow();
            assertTrue(tx.compareAndSet(LedgerTable.BINDING, row.version(), new LedgerEntry(bindingId,
                    row.version() + 1, tx.now().minusSeconds(8 * 86400L), row.payload(), row.fields())));
            return null;
        });
        cleaner.clean();
        assertFalse(retention.paused());
        ledger.transaction(tx -> {
            assertTrue(tx.read(LedgerTable.OPERATION, id, false).isEmpty());
            assertTrue(tx.read(LedgerTable.TOKEN, state, false).isEmpty());
            assertTrue(tx.read(LedgerTable.BINDING, bindingId, false).isEmpty());
            return null;
        });
    }

    @Test
    void expiredLoginWithoutMatchingStateAndUnknownIssuedCandidateStayProtected() {
        var unknown = unknownLogin();
        var pendingId = unknown.transaction().getTransactionId();
        expire(LedgerTable.OPERATION, pendingId);
        var stale = createLogin(Instant.now().minusSeconds(120));
        expire(LedgerTable.TOKEN, ledger.digest(LedgerTokenKind.BFF_STATE.getValue(), stale.getState()));
        var live = createLogin(Instant.now().plusSeconds(120));
        var retention = new SecurityRetentionProperties();
        enableChainCleanup(retention);
        new LedgerRetention(ledger, retention, bff).clean();
        assertFalse(retention.paused());
        assertEquals(BffLoginStage.LOGIN.getValue(), loginStage(live.getTransactionId()));
        assertEquals(BffLoginStage.LOGIN.getValue(), loginStage(stale.getTransactionId()));
        assertEquals(BffLoginStage.UNKNOWN.getValue(), loginStage(pendingId));
    }

    private void enableChainCleanup(SecurityRetentionProperties retention) {
        retention.setMode(SecurityRetentionProperties.Mode.ENFORCE);
        retention.setProofWritesEnabled(true);
        retention.setEnabled(Set.of(SecurityRetentionProperties.Kind.CHAIN));
        retention.setCutoverAt(Instant.now());
        retention.afterPropertiesSet();
    }

    private String loginStage(String id) {
        return ledger.transaction(tx -> tx.read(LedgerTable.OPERATION, id, false)
                .orElseThrow().fields().get(LedgerField.STATUS));
    }

    private LoginTransaction createLogin(Instant expiresAt) {
        var tx = new LoginTransaction(); tx.setTransactionId(random()); tx.setAppId(appId); tx.setDomain(domain);
        tx.setBindingId(binding.getBindingId()); tx.setStage(BffLoginStage.LOGIN);
        tx.setState(random()); tx.setCodeVerifier(random()); tx.setExpiresAt(expiresAt.getEpochSecond());
        var create = command(BffLedgerAction.CREATE_TRANSACTION);
        create.setTransaction(tx);
        return bff.execute(create).getTransaction();
    }

    Prepared prepareLogin(String tenant, String account, Instant registeredDeadline, String device) {
        var tx = claim(createLogin(Instant.now().plusSeconds(600)));
        var user = InUser.stateless(Long.valueOf(account), tenant == null ? null : Long.valueOf(tenant), "client", "0", "0", "account", List.of(), departments(tenant), Map.of())
                .toBuilder().authorizationContext(identity(account, tenant).context()).build();
        var principal = UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
        String sid = UUID.randomUUID().toString(); String code = random(); Instant now = Instant.now();
        var request = OAuth2AuthorizationRequest.authorizationCode().authorizationUri("https://auth.example.test/oauth2/authorize")
                .clientId("client").redirectUri("https://example.test/callback").scope("system").state(tx.getState()).build();
        authorizations.save(OAuth2Authorization.withRegisteredClient(client).id(sid).principalName("account").authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizedScopes(Set.of("system")).attribute(Principal.class.getName(), principal)
                .attribute(LedgerCredentialAdmission.PROOF_ATTRIBUTE, new LedgerCredentialAdmission(ledger).capture(user))
                .attribute(OAuth2AuthorizationRequest.class.getName(), request)
                .token(new OAuth2AuthorizationCode(code, now, now.plusSeconds(300))).build());
        if (sampling) sampleStorage("code", tx.getTransactionId());
        var base = authorizations.findByToken(code, new OAuth2TokenType(OAuth2ParameterNames.CODE));
        Instant cutoff = Instant.ofEpochSecond(((Number) base.getAttribute(AbsoluteTokenExpiry.ATTRIBUTE)).longValue());
        var result = preliminary(tx, tenant, registeredDeadline == null ? cutoff : registeredDeadline); result.setSid(sid);
        if (device != null) { result.setFingerprint(device); result.setFingerprintMode(BffFingerprintMode.DEVICE); }
        var register = command(BffLedgerAction.REGISTER_ISSUANCE); register.setTransaction(tx); register.setSession(result); bff.execute(register);
        base = authorizations.findByToken(code, new OAuth2TokenType(OAuth2ParameterNames.CODE));
        cutoff = Instant.ofEpochSecond(((Number) base.getAttribute(AbsoluteTokenExpiry.ATTRIBUTE)).longValue());
        String access = "login-access-" + UUID.randomUUID();
        var codeToken = base.getToken(OAuth2AuthorizationCode.class).getToken();
        var exchange = OAuth2Authorization.from(base).token(codeToken, metadata -> metadata.put(OAuth2Authorization.Token.INVALIDATED_METADATA_NAME, true))
                .token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, access, now, cutoff, Set.of("system")));
        if (withRefresh) exchange.refreshToken(new OAuth2RefreshToken(random(), now, cutoff));
        authorizations.save(exchange.build());
        result.setAccessToken(access);
        return new Prepared(tx, result);
    }
    Prepared prepareSwitch(BffSession source, String tenant) {
        var tx = new LoginTransaction(); tx.setTransactionId(random()); tx.setAppId(BffConstants.APP_TENANT); tx.setDomain(AuthorizationDomain.TENANT);
        tx.setBindingId(binding.getBindingId()); tx.setKind(BffTransactionKind.ORGANIZATION_SWITCH); tx.setStage(BffLoginStage.LOGIN);
        tx.setSourceSessionId(source.getSessionId()); tx.setSourceSid(source.getSid()); tx.setSourceContextVersion(source.getTransactionId()); tx.setSourceUserId(source.getUserId());
        tx.setSourceFingerprint(source.getFingerprint()); tx.setSourceFingerprintMode(source.getFingerprintMode()); tx.setTargetTenantId(tenant); tx.setIssuedSid(UUID.randomUUID().toString());
        tx.setResultSessionId(random()); tx.setExpiresAt(source.getExpiresAt()); tx.setAuthenticationExpiresAt(source.getExpiresAt());
        var create = command(BffLedgerAction.CREATE_TRANSACTION); create.setTransaction(tx); tx = bff.execute(create).getTransaction(); tx = claim(tx);
        var result = preliminary(tx, tenant, Instant.ofEpochSecond(source.getExpiresAt())); result.setSid(tx.getIssuedSid());
        result.setFingerprintMode(source.getFingerprintMode());
        result.setFingerprint(source.getFingerprint());
        var register = command(BffLedgerAction.REGISTER_ISSUANCE); register.setTransaction(tx); register.setSession(result); bff.execute(register);
        var proof = new TenantSessionProof(source.getAccessToken(), source.getSid(), source.getUserId(), source.getTenantId(), source.getClientId(), Instant.ofEpochSecond(source.getExpiresAt()));
        var issued = switches.issue(tx.getTransactionId(), new TenantSwitchIssueRequest(proof, tenant, tx.getIssuedSid()));
        result.setAccessToken(issued.accessToken()); result.setRefreshToken(issued.refreshToken());
        return new Prepared(tx, result);
    }
    BffSession finish(Prepared item) {
        var request = command(BffLedgerAction.COMMIT); request.setTransaction(item.transaction()); request.setSession(item.session());
        return bff.execute(request).getSession();
    }
    private boolean competingFinish(CountDownLatch start, Prepared item) throws Exception {
        assertTrue(start.await(10, TimeUnit.SECONDS));
        try { finish(item); return true; } catch (BizException | OAuth2AuthenticationException conflict) { return false; }
    }
    private LoginTransaction claim(LoginTransaction value) {
        long old = value.getVersion(); var before = value.getStage(); value.setVersion(old + 1); value.setStage(BffLoginStage.AUTHENTICATING); value.setLeaseUntil(Instant.now().plusSeconds(30).getEpochSecond());
        var claim = command(BffLedgerAction.TRANSITION); claim.setTransaction(value); claim.setExpectedVersion(old); claim.setExpectedStage(before);
        return bff.execute(claim).getTransaction();
    }
    private BffSession preliminary(LoginTransaction tx, String tenant, Instant cutoff) {
        var value = new BffSession(); value.setAppId(tx.getAppId()); value.setBindingId(tx.getBindingId()); value.setTransactionId(tx.getTransactionId());
        value.setSessionId(tx.getResultSessionId()); value.setClientId("client"); value.setDomain(domain.getValue()); value.setTenantId(tenant); value.setExpiresAt(cutoff.getEpochSecond());
        return value;
    }
    private BffLedgerResult logout(BffSession original) { var request = command(BffLedgerAction.LOGOUT); request.setContextVersion(original.getTransactionId()); return bff.execute(request); }
    BffSession readCookie(BffSession original) { var request = command(BffLedgerAction.READ_SESSION); request.setId(original.getSessionId()); return bff.execute(request).getSession(); }
    BffLedgerCommand command(BffLedgerAction action) { var value = new BffLedgerCommand(); value.setAction(action); value.setAppId(appId); value.setBindingId(binding == null ? null : binding.getBindingId()); return value; }
    private List<Long> departments(String tenant) {
        return tenant == null ? List.of() : List.of(Long.parseLong(tenant) * 10 + 1);
    }
    private OrganizationIdentity identity(String account, String tenant) { return new OrganizationIdentity(new AuthorizationContext(domain, tenant, account, "member-" + tenant), "account", departments(tenant)); }
    String random() { byte[] value = new byte[32]; new java.security.SecureRandom().nextBytes(value); return Base64.getUrlEncoder().withoutPadding().encodeToString(value); }

    /**
     * <p>已签但尚未激活的固定BFF操作。</p>
     * @param transaction 原事务
     * @param session 候选会话
     * @author jy
     * @since 1.0.0
     */
    record Prepared(LoginTransaction transaction, BffSession session) { }

    @Test void passwordGraceOnlyAtLoginCommitAndNeverOnRecoveryOrSwitch() {
        var peer = mock(SecurityMutationTransport.class);
        authorizations.setGrace(new LedgerPasswordGrace(ledger, peer));
        Mockito.when(peer.reserve(Mockito.any())).thenAnswer(call -> {
            CredentialGrace.Request req = call.getArgument(0);
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            return new CredentialGrace.Reply(req.digest(), "RESERVED");
        });
        var candidate = graceCandidate();
        Mockito.verifyNoInteractions(peer);
        var result = finish(candidate);
        assertEquals(result.getSid(), recover(result).getSid());
        assertEquals(result.getSid(), finish(candidate).getSid());
        finish(prepareSwitch(result, "3"));
        Mockito.verify(peer).reserve(Mockito.any());
    }

    private Prepared graceCandidate() {
        Prepared candidate;
        try {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
            LedgerCredentialAdmission.requestAttribute(LedgerCredentialAdmission.WINDOW,
                    "reserve|2020-01-01T00:00:00Z|" + "c".repeat(64) + "|-");
            candidate = prepareLogin("2", "1", null);
        } finally { RequestContextHolder.resetRequestAttributes(); }
        return candidate;
    }

    @Test void lostGraceReservationRetriesOriginalRequestAfterUnknownTransition() {
        var peer = mock(SecurityMutationTransport.class);
        authorizations.setGrace(new LedgerPasswordGrace(ledger, peer));
        var attempts = new ArrayList<CredentialGrace.Request>();
        when(peer.reserve(any())).thenAnswer(call -> {
            CredentialGrace.Request req = call.getArgument(0);
            attempts.add(req);
            if (attempts.size() == 1) throw new IllegalStateException("lost response");
            return new CredentialGrace.Reply(req.digest(), "RESERVED");
        });
        var candidate = graceCandidate();
        assertThrows(IllegalStateException.class, () -> finish(candidate));
        var value = candidate.transaction();
        var transition = command(BffLedgerAction.TRANSITION);
        transition.setExpectedVersion(value.getVersion());
        transition.setExpectedStage(value.getStage());
        value.setVersion(value.getVersion() + 1);
        value.setStage(BffLoginStage.UNKNOWN);
        transition.setTransaction(value);
        assertEquals(BffLoginStage.UNKNOWN, bff.execute(transition).getTransaction().getStage());
        bff.completeCandidate(value.getTransactionId());
        assertEquals(2, attempts.size());
        assertEquals(attempts.getFirst(), attempts.getLast());
        assertEquals(candidate.session().getSid(), recover(candidate.session()).getSid());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox WHERE id LIKE 'grace:%'", Integer.class));
    }

    boolean withRefresh;
    private boolean sampling;
    private long startStatements, startWrites, startPosition;

    @Test
    @Tag(POOLED_SAMPLE)
    @EnabledIfEnvironmentVariable(named = "P5_SAMPLES", matches = "true")
    void syntheticStorageAndReadSample() {
        startStatements = statements();
        startWrites = writes();
        startPosition = binlog();
        sampling = true;
        var first = login("2", "1");
        sampleStorage("login", first.getTransactionId());
        var current = finish(prepareSwitch(first, "3"));
        sampleStorage("switch", current.getTransactionId());
        var confirm = command(BffLedgerAction.CONFIRM);
        confirm.setId(current.getSessionId());
        assertTrue(bff.execute(confirm).isAccepted());
        for (int i = 0; i < 20; i++) assertNotNull(readCookie(current));
        long statements = statements();
        long[] times = new long[200];
        for (int i = 0; i < times.length; i++) {
            long start = System.nanoTime();
            assertNotNull(readCookie(current));
            times[i] = (System.nanoTime() - start) / 1000;
        }
        long sql = statements() - statements;
        assertTrue(sql > 0, "Use an isolated MySQL with space in performance_schema digest summaries");
        java.util.Arrays.sort(times);
        System.out.printf("P5 read sql=%d total=%d p95_us=%d p99_us=%d%n", sql, times.length, times[189], times[197]);
    }

    @Test
    @Tag(POOLED_SAMPLE)
    @EnabledIfEnvironmentVariable(named = "P5_SAMPLES", matches = "true")
    void syntheticLoginLatency() {
        long[] times = new long[100];
        for (int i = -5; i < times.length; i++) {
            long start = System.nanoTime();
            newBinding();
            var result = login("2", Integer.toString(1000 + i));
            if (i >= 0) times[i] = (System.nanoTime() - start) / 1000;
            assertNotNull(result);
        }
        var pool = assertInstanceOf(com.alibaba.druid.pool.DruidDataSource.class, jdbc.getDataSource());
        assertTrue(pool.getCreateCount() > 0 && pool.getCreateCount() <= pool.getMaxActive());
        System.out.printf("P5 ledger physical connections=%d%n", pool.getCreateCount());
        Arrays.sort(times);
        System.out.printf("P5 login n=%d p95_us=%d p99_us=%d%n", times.length, times[94], times[98]);
        for (var table : LedgerTable.values()) admin.execute("ANALYZE TABLE " + database + "." + table.getValue());
        var size = admin.queryForMap("SELECT SUM(DATA_LENGTH) AS data_bytes, SUM(INDEX_LENGTH) AS index_bytes "
                + "FROM information_schema.TABLES WHERE TABLE_SCHEMA=?", database);
        System.out.printf("P5 physical data=%s indexes=%s%n", size.get("data_bytes"), size.get("index_bytes"));
    }

    private long binlog() {
        return ((Number) admin.queryForMap("SHOW BINARY LOG STATUS").get("Position")).longValue();
    }

    private long writes() {
        return admin.queryForObject("SELECT COALESCE(SUM(COUNT_STAR),0) FROM performance_schema.events_statements_summary_by_digest "
                + "WHERE SCHEMA_NAME=? AND DIGEST_TEXT REGEXP '^(INSERT|UPDATE|DELETE|REPLACE)'", Long.class, database);
    }

    private long statements() {
        return admin.queryForObject("SELECT COALESCE(SUM(COUNT_STAR),0) FROM performance_schema.events_statements_summary_by_digest "
                + "WHERE SCHEMA_NAME=?", Long.class, database);
    }

    private void sampleStorage(String phase, String operation) {
        long count = statements();
        long bytes = 0, rows = 0;
        for (LedgerTable table : LedgerTable.values()) {
            if (table == LedgerTable.CONTROL) continue;
            var values = admin.queryForMap("SELECT COUNT(*) AS n, COALESCE(SUM(OCTET_LENGTH(payload)),0) AS size FROM "
                    + database + "." + table.getValue());
            rows += ((Number) values.get("n")).longValue();
            bytes += ((Number) values.get("size")).longValue();
        }
        var op = admin.queryForObject("SELECT OCTET_LENGTH(payload) FROM " + database + ".auth_security_operation WHERE id=?", Long.class, operation);
        var cookie = admin.queryForObject("SELECT COALESCE(SUM(OCTET_LENGTH(payload)),0) FROM " + database
                + ".auth_security_token WHERE token_type='bff_cookie' AND family_id=?", Long.class, operation);
        var tasks = admin.queryForObject("SELECT COUNT(*) FROM " + database + ".auth_security_outbox", Long.class);
        var projections = admin.queryForObject("SELECT COUNT(*) FROM " + database
                + ".auth_security_outbox WHERE outbox_channel='PROJECTION'", Long.class);
        System.out.printf("P5 %s op=%d cookie=%d all=%d rows=%d tasks=%d projection=%d sql=%d writes=%d binlog=%d%n",
                phase, op, cookie, bytes, rows, tasks, projections, count - startStatements, writes() - startWrites,
                binlog() - startPosition);
    }
}
