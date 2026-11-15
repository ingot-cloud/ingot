package com.ingot.cloud.auth.ledger;

import java.security.Principal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import com.ingot.cloud.auth.api.model.dto.*;
import com.ingot.cloud.auth.service.biz.OrganizationTokenIssuer;
import com.ingot.cloud.auth.service.biz.StrictOrganizationTokenVerifier;
import com.ingot.cloud.iam.api.model.dto.user.OrganizationIdentity;
import com.ingot.cloud.iam.api.rpc.RemoteIamOrganizationService;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.authentication.AuthenticatedMemberBinder;
import com.ingot.framework.security.oauth2.server.authorization.session.concurrency.SessionConcurrencyRule;
import com.ingot.framework.security.oauth2.server.authorization.token.AbsoluteTokenExpiry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.client.*;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenGenerator;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * <p>真实MySQL验证幂等结果和候选原子登记；验签/IAM使用夹具，不能替代真实JWT/多节点验收。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerSwitchIssuanceIntegrationTest extends LedgerMysqlFixture {
    private RegisteredClient client;
    private RegisteredClientRepository clients;
    private LedgerAuthorizations authorizations;
    private StrictOrganizationTokenVerifier verifier;
    private RemoteIamOrganizationService iam;
    private TenantSwitchIssueRequest request;
    private Instant issued;
    private Instant deadline;
    private final AtomicInteger computations = new AtomicInteger();

    @BeforeEach
    void prepareSource() {
        client = RegisteredClient.withId("registered").clientId("client").scope("system")
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN).redirectUri("https://example.test/callback").build();
        clients = new InMemoryRegisteredClientRepository(client);
        authorizations = new LedgerAuthorizations(ledger, new LedgerAuthorizationCodec(clients), clients,
                mock(AuthenticatedMemberBinder.class), user -> SessionConcurrencyRule.unlimited(), Set.of());
        issued = Instant.now().truncatedTo(ChronoUnit.SECONDS); deadline = issued.plusSeconds(120);
        var user = InUser.stateless(1L, 2L, "client", "0", "0", "account", List.of(), List.of(21L), Map.of())
                .toBuilder().authorizationContext(new AuthorizationContext(AuthorizationDomain.TENANT, "2", "1", "102")).build();
        var principal = UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
        var source = OAuth2Authorization.withRegisteredClient(client).id("source").principalName("account")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).authorizedScopes(Set.of("system"))
                .attribute(Principal.class.getName(), principal).attribute(AbsoluteTokenExpiry.ATTRIBUTE, deadline.getEpochSecond())
                .token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "source-access", issued, deadline, Set.of("system")))
                .refreshToken(new OAuth2RefreshToken("source-refresh", issued, deadline)).build();
        authorizations.save(source);
        var online = authorizations.session("source").orElseThrow();
        verifier = mock(StrictOrganizationTokenVerifier.class);
        when(verifier.verify(any())).thenReturn(online);
        when(verifier.deadline(any(), any())).thenReturn(deadline);
        iam = mock(RemoteIamOrganizationService.class);
        when(iam.identity(any())).thenReturn(R.ok(new OrganizationIdentity(
                new AuthorizationContext(AuthorizationDomain.TENANT, "3", "1", "103"), "account", List.of(31L, 32L))));
        request = new TenantSwitchIssueRequest(new TenantSessionProof("source-access", "source", 1L, "2", "client", deadline), "3", UUID.randomUUID().toString());
    }

    @Test
    void sameOperationReturnsIdenticalCandidateWithoutRepeatingComputation() {
        var operations = operations(issuer(null, null));
        String id = operations.prepare(request);
        var first = operations.issue(id, request);
        var repeated = operations.issue(id, request);
        assertEquals(first, repeated);
        assertEquals(1, computations.get());
        assertTrue(authorizations.resolveAccessToken(first.accessToken(), first.sid()).isEmpty());
        assertTrue(authorizations.resolveAccessToken("source-access", "source").isPresent());
        assertEquals(deadline, first.expiresAt());
    }

    @Test
    void unknownOrChangedOperationNeverIssues() {
        var operations = operations(issuer(null, null));
        assertThrows(BizException.class, () -> operations.issue("unknown", request));
        String id = operations.prepare(request);
        var changed = new TenantSwitchIssueRequest(request.proof(), "4", request.resultSid());
        assertThrows(BizException.class, () -> operations.issue(id, changed));
        assertEquals(0, computations.get());
    }

    @Test
    void twoWorkersCannotComputeInTheSameLease() throws Exception {
        var entered = new CountDownLatch(1); var proceed = new CountDownLatch(1);
        var operations = operations(issuer(entered, proceed));
        String id = operations.prepare(request);
        try (var workers = Executors.newSingleThreadExecutor()) {
            var first = workers.submit(() -> operations.issue(id, request));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertThrows(BizException.class, () -> operations.issue(id, request));
            proceed.countDown(); assertNotNull(first.get(10, TimeUnit.SECONDS));
        } finally { proceed.countDown(); }
        assertEquals(1, computations.get());
    }

    @Test
    void lostIssuanceReplyRecoversCommittedBytesAfterNewNode() {
        var real = issuer(null, null);
        var dropped = spy(real);
        doAnswer(call -> {
            call.callRealMethod();
            throw new org.springframework.dao.DataAccessResourceFailureException("reply lost after candidate commit");
        }).when(dropped).issueCandidate(anyString(), anyLong(), anyString(), anyLong(), any(), any(), any(), any());
        var operations = operations(dropped);
        String id = operations.prepare(request);
        assertThrows(org.springframework.dao.DataAccessException.class, () -> operations.issue(id, request));
        var recovered = operations(real).issue(id, request);
        assertEquals("candidate-access-1", recovered.accessToken());
        assertEquals(1, computations.get());
    }

    @Test
    void expiredWorkerCannotRegisterOrLaterUseItsDiscardedToken() throws Exception {
        var entered = new CountDownLatch(1); var proceed = new CountDownLatch(1);
        var operations = operations(issuer(entered, proceed));
        String id = operations.prepare(request);
        try (var workers = Executors.newSingleThreadExecutor()) {
            var oldWorker = workers.submit(() -> operations.issue(id, request));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            ledger.transaction(tx -> {
                var op = tx.read(LedgerTable.OPERATION, id, true).orElseThrow();
                var fields = new java.util.EnumMap<LedgerField, String>(LedgerField.class); fields.putAll(op.fields());
                fields.put(LedgerField.LEASE_FENCE, "2"); fields.put(LedgerField.LEASE_UNTIL, tx.now().minusSeconds(1).toString());
                assertTrue(tx.compareAndSet(LedgerTable.OPERATION, op.version(), new LedgerEntry(id, op.version() + 1, op.expiresAt(), op.payload(), fields)));
                return null;
            });
            proceed.countDown();
            assertThrows(java.util.concurrent.ExecutionException.class, () -> oldWorker.get(10, TimeUnit.SECONDS));
        } finally { proceed.countDown(); }
        assertNull(authorizations.findById(request.resultSid()));
        var accepted = operations(issuer(null, null)).issue(id, request);
        assertEquals("candidate-access-2", accepted.accessToken());
        activateCandidate();
        assertTrue(authorizations.resolveAccessToken("candidate-access-1", request.resultSid()).isEmpty());
        assertTrue(authorizations.resolveAccessToken("candidate-access-2", request.resultSid()).isPresent());
    }

    @Test
    void logoutDuringComputationPreventsAllCandidateWrites() throws Exception {
        var entered = new CountDownLatch(1); var proceed = new CountDownLatch(1);
        var operations = operations(issuer(entered, proceed));
        String id = operations.prepare(request);
        try (var workers = Executors.newSingleThreadExecutor()) {
            var pending = workers.submit(() -> operations.issue(id, request));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertTrue(authorizations.revoke("source"));
            proceed.countDown();
            assertThrows(java.util.concurrent.ExecutionException.class, () -> pending.get(10, TimeUnit.SECONDS));
        } finally { proceed.countDown(); }
        assertNull(authorizations.findById(request.resultSid()));
        assertTrue(authorizations.resolveAccessToken("candidate-access-1", request.resultSid()).isEmpty());
        assertThrows(BizException.class, () -> operations.result(id, request));
    }

    private LedgerSwitchIssuance operations(OrganizationTokenIssuer issuer) {
        return new LedgerSwitchIssuance(ledger, authorizations, verifier, iam, issuer);
    }
    private OrganizationTokenIssuer issuer(CountDownLatch entered, CountDownLatch proceed) {
        OAuth2TokenGenerator<OAuth2Token> generator = context -> {
            if (OAuth2TokenType.ACCESS_TOKEN.equals(context.getTokenType())) {
                int number = computations.incrementAndGet();
                if (entered != null) entered.countDown();
                if (proceed != null) try { assertTrue(proceed.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException exception) { Thread.currentThread().interrupt(); throw new IllegalStateException(exception); }
                return new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "candidate-access-" + number, issued, deadline, Set.of("system"));
            }
            if (OAuth2TokenType.REFRESH_TOKEN.equals(context.getTokenType())) return new OAuth2RefreshToken("candidate-refresh-" + computations.get(), issued, deadline);
            return null;
        };
        return new OrganizationTokenIssuer(clients, generator, authorizations, new LedgerOnlineTokens(authorizations),
                AuthorizationServerSettings.builder().issuer("https://auth.example.test").build());
    }
    private void activateCandidate() {
        var rule = authorizations.activationRule(request.resultSid());
        ledger.transaction(tx -> {
            var candidate = tx.read(LedgerTable.SESSION, request.resultSid(), false).orElseThrow();
            String rootId = candidate.fields().get(LedgerField.ROOT_ID);
            var root = tx.read(LedgerTable.CONTEXT, rootId, true).orElseThrow();
            authorizations.retire(tx, tx.read(LedgerTable.SESSION, "source", true).orElseThrow(), LedgerLifecycle.RETIRED);
            authorizations.activate(tx, request.resultSid(), rootId, 1, deadline, rule);
            var fields = new java.util.EnumMap<LedgerField, String>(LedgerField.class); fields.putAll(root.fields());
            fields.put(LedgerField.CURRENT_SID, request.resultSid()); fields.put(LedgerField.GENERATION, "1");
            fields.put(LedgerField.ABSOLUTE_EXPIRES_AT, deadline.toString());
            assertTrue(tx.compareAndSet(LedgerTable.CONTEXT, root.version(), new LedgerEntry(root.id(), root.version() + 1, deadline, root.payload(), fields)));
            return null;
        });
    }
}
