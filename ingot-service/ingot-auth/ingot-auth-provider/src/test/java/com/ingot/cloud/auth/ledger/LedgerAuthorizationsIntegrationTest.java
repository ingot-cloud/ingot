package com.ingot.cloud.auth.ledger;

import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import com.ingot.framework.security.oauth2.server.authorization.SecurityMutationTransport;
import com.ingot.framework.commons.model.security.CredentialGrace;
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
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.bff.LoginTransaction;
import com.ingot.framework.commons.model.bff.BffLoginStage;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.authentication.AuthenticatedMemberBinder;
import com.ingot.framework.security.oauth2.server.authorization.session.concurrency.SessionConcurrencyRule;
import com.ingot.framework.security.oauth2.server.authorization.token.AbsoluteTokenExpiry;
import com.ingot.framework.security.oauth2.server.authorization.authentication.InOAuth2AuthorizationCodeAuthenticationProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AccessTokenAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2RefreshTokenAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2RefreshTokenAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.*;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenGenerator;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * <p>真实MySQL验证Auth凭据生效、轮换、撤销及旧执行者竞争，独立于Redis内容。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerAuthorizationsIntegrationTest extends LedgerMysqlFixture {
    private RegisteredClient client;
    private RegisteredClientRepository clients;
    private LedgerAuthorizations authorizations;
    private Instant issued;
    private Instant cutoff;

    @BeforeEach
    void prepareAuthorizations() {
        client = RegisteredClient.withId("registered").clientId("client")
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN).redirectUri("https://example.test/callback").scope("system")
                .tokenSettings(TokenSettings.builder().reuseRefreshTokens(false).build()).build();
        clients = new InMemoryRegisteredClientRepository(client);
        authorizations = service(Set.of());
        issued = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        cutoff = issued.plusSeconds(120);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = LedgerField.class,
            names = {"ROOT_ID", "GENERATION", "TOKEN_TYPE", "FAMILY_ID"})
    void accessIndexMustAgreeWithSessionOwnership(LedgerField field) {
        authorizations.save(authorization("sid", 2L, "access-1", "refresh-1"));
        ledger.transaction(tx -> {
            var key = tx.digest(LedgerTokenKind.ACCESS.getValue(), "access-1");
            var token = tx.read(LedgerTable.TOKEN, key, true).orElseThrow();
            var fields = new java.util.EnumMap<>(token.fields());
            fields.put(field, switch (field) {
                case TOKEN_TYPE -> LedgerTokenKind.REFRESH.getValue();
                case GENERATION -> "99";
                default -> "unrelated";
            });
            assertTrue(tx.compareAndSet(LedgerTable.TOKEN, token.version(),
                    new LedgerEntry(key, token.version() + 1, token.expiresAt(), token.payload(), fields)));
            return null;
        });
        assertTrue(authorizations.resolveAccessToken("access-1", "sid").isEmpty());
    }

    @Test
    void refreshUsesOneDecodedSnapshotAndRechecksItsOwnDeadlineAfterScopes() {
        Instant refreshEnd = issued.plusSeconds(80);
        authorizations.save(OAuth2Authorization.from(authorization("sid", 2L, "access", null))
                .refreshToken(new OAuth2RefreshToken("refresh", issued, refreshEnd)).build());
        var db = spy(ledger);
        var codec = spy(new LedgerAuthorizationCodec(clients));
        var reader = new LedgerAuthorizations(db, codec, clients, mock(AuthenticatedMemberBinder.class),
                user -> SessionConcurrencyRule.unlimited(), Set.of());
        assertNotNull(reader.findByToken("refresh", OAuth2TokenType.REFRESH_TOKEN));
        verify(codec).decode(anyString());
        verify(db).now();
        // 模拟预检之后才到达 RT 的截止。会话与 AT 的截止都更晚。
        doReturn(refreshEnd).when(db).now();
        assertNull(reader.findByToken("refresh", OAuth2TokenType.REFRESH_TOKEN));
        assertTrue(reader.resolveAccessToken("access", "sid").isPresent());
    }

    @Test
    void refreshSaveDecodesOncePerTransactionAndConsumesPreviousCredential() {
        authorizations.save(authorization("sid", 2L, "access", "refresh"));
        var base = authorizations.findByToken("refresh", OAuth2TokenType.REFRESH_TOKEN);
        var codec = spy(new LedgerAuthorizationCodec(clients));
        var writer = new LedgerAuthorizations(ledger, codec, clients, mock(AuthenticatedMemberBinder.class),
                user -> SessionConcurrencyRule.unlimited(), Set.of());
        writer.save(renew(base, "next-access", "next-refresh"));
        // 外层准备和加锁写入分属不同事务，各解码一次。
        verify(codec, times(2)).decode(anyString());
        assertNull(authorizations.findByToken("refresh", OAuth2TokenType.REFRESH_TOKEN));
        assertNotNull(authorizations.findByToken("next-refresh", OAuth2TokenType.REFRESH_TOKEN));
    }

    @Test
    void onlyRegisteredAccessTokensAreAcceptedAndPreviousLegitimateAccessSurvivesRefresh() {
        var initial = authorization("sid", 2L, "access-1", "refresh-1");
        authorizations.save(initial);
        assertTrue(authorizations.resolveAccessToken("access-1", "sid").isPresent());
        assertTrue(authorizations.resolveAccessToken("discarded-candidate", "sid").isEmpty());
        assertTrue(authorizations.resolveAccessToken("access-1", "wrong-sid").isEmpty());
        var base = authorizations.findByToken("refresh-1", OAuth2TokenType.REFRESH_TOKEN);
        assertNotNull(base);
        authorizations.save(renew(base, "access-2", "refresh-2"));
        assertTrue(authorizations.resolveAccessToken("access-1", "sid").isPresent());
        assertTrue(authorizations.resolveAccessToken("access-2", "sid").isPresent());
        assertNull(authorizations.findByToken("refresh-1", OAuth2TokenType.REFRESH_TOKEN));
        assertNotNull(authorizations.findByToken("refresh-2", OAuth2TokenType.REFRESH_TOKEN));
    }

    @Test
    void accessDeadlineStillAppliesWhileSessionAndRefreshRemainLive() {
        var initial = OAuth2Authorization.from(authorization("sid", 2L, "expired-access", "live-refresh"))
                .token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "expired-access",
                        issued.minusSeconds(60), issued.minusSeconds(1), Set.of("system"))).build();
        authorizations.save(initial);
        assertTrue(authorizations.session("sid").isPresent());
        assertNotNull(authorizations.findByToken("live-refresh", OAuth2TokenType.REFRESH_TOKEN));
        assertTrue(authorizations.resolveAccessToken("expired-access", "sid").isEmpty());
    }

    @Test
    void onlineLookupRequiresValidControlEvenForAnUnknownToken() {
        authorizations.save(authorization("sid", 2L, "access", "refresh"));
        assertTrue(authorizations.resolveAccessToken("unknown", "sid").isEmpty());
        jdbc.update("UPDATE auth_security_control SET version=version+1 WHERE id=?", JdbcSecurityLedger.CONTROL_ID);
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> authorizations.resolveAccessToken("access", "sid"));
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> authorizations.resolveAccessToken("unknown", "sid"));
        jdbc.update("DELETE FROM auth_security_control WHERE id=?", JdbcSecurityLedger.CONTROL_ID);
        assertThrows(org.springframework.dao.DataAccessResourceFailureException.class,
                () -> authorizations.resolveAccessToken("unknown", "sid"));
    }

    @Test
    void joinedRootStillAuthenticatesItsEncryptedIndexes() {
        authorizations.save(authorization("sid", 2L, "access", "refresh"));
        assertTrue(authorizations.resolveAccessToken("access", "sid").isPresent());
        jdbc.update("UPDATE auth_security_context SET generation=generation+1 WHERE id=(SELECT root_id FROM auth_security_session WHERE id=?)", "sid");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> authorizations.resolveAccessToken("access", "sid"));
    }

    @Test
    void missingScopeCannotDefaultToAnActiveEpoch() {
        authorizations.save(authorization("sid", 2L, "access", "refresh"));
        assertTrue(authorizations.resolveAccessToken("access", "sid").isPresent());
        Map<String, Long> scopes = authorizations.findById("sid").getAttribute(LedgerAuthorizations.SCOPES);
        assertFalse(scopes.isEmpty());
        jdbc.update("DELETE FROM auth_security_scope WHERE id=?", scopes.keySet().iterator().next());
        assertTrue(authorizations.resolveAccessToken("access", "sid").isEmpty());
    }

    @Test
    void bffCandidateCannotAuthenticateBeforeAtomicActivation() {
        authorizations = service(Set.of("client"));
        String operationId = prepareBffOperation();
        authorizations.save(OAuth2Authorization.from(authorization("sid", 2L, "access", null)).attribute(LedgerAuthorizations.OPERATION, operationId).build());
        assertTrue(authorizations.session("sid").isEmpty());
        assertTrue(authorizations.resolveAccessToken("access", "sid").isEmpty());
        assertTrue(authorizations.candidate("sid", "access").isPresent());
        var rule = authorizations.activationRule("sid");
        ledger.transaction(tx -> {
            var candidate = tx.read(LedgerTable.SESSION, "sid", false).orElseThrow();
            String rootId = candidate.fields().get(LedgerField.ROOT_ID);
            authorizations.activate(tx, "sid", rootId, 0, cutoff, rule);
            var root = tx.read(LedgerTable.CONTEXT, rootId, true).orElseThrow();
            var fields = new java.util.EnumMap<LedgerField, String>(LedgerField.class); fields.putAll(root.fields());
            fields.put(LedgerField.STATUS, LedgerLifecycle.ACTIVE.getValue());
            assertTrue(tx.compareAndSet(LedgerTable.CONTEXT, root.version(), new LedgerEntry(rootId, root.version() + 1, cutoff, root.payload(), fields)));
            return null;
        });
        assertTrue(authorizations.resolveAccessToken("access", "sid").isPresent());
    }

    @Test
    void staleRefreshAndNewServiceInstanceCannotResurrectRevokedSession() {
        authorizations.save(authorization("sid", 2L, "access-1", "refresh-1"));
        var stale = authorizations.findByToken("refresh-1", OAuth2TokenType.REFRESH_TOKEN);
        assertTrue(authorizations.revoke("sid"));
        var restarted = service(Set.of());
        assertThrows(OAuth2AuthenticationException.class, () -> restarted.save(renew(stale, "late-access", "late-refresh")));
        assertTrue(restarted.resolveAccessToken("access-1", "sid").isEmpty());
        assertTrue(restarted.resolveAccessToken("late-access", "sid").isEmpty());
        assertNull(restarted.findByToken("refresh-1", OAuth2TokenType.REFRESH_TOKEN));
        assertFalse(restarted.revoke("sid"));
    }

    @Test
    void racingRefreshRequestsCommitOnlyOneSuccessor() throws Exception {
        authorizations.save(authorization("sid", 2L, "access-1", "refresh-1"));
        var first = authorizations.findByToken("refresh-1", OAuth2TokenType.REFRESH_TOKEN);
        var second = authorizations.findByToken("refresh-1", OAuth2TokenType.REFRESH_TOKEN);
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var a = workers.submit(() -> refreshAfter(start, first, "A"));
            var b = workers.submit(() -> refreshAfter(start, second, "B"));
            start.countDown();
            assertNotEquals(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
        }
        assertNull(authorizations.findByToken("refresh-1", OAuth2TokenType.REFRESH_TOKEN));
        assertNotEquals(authorizations.resolveAccessToken("access-A", "sid").isPresent(), authorizations.resolveAccessToken("access-B", "sid").isPresent());
    }

    @Test
    void logoutRacingRefreshLeavesNoOldOrNewCredentialUsable() throws Exception {
        authorizations.save(authorization("sid", 2L, "access-1", "refresh-1"));
        var base = authorizations.findByToken("refresh-1", OAuth2TokenType.REFRESH_TOKEN);
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var refresh = workers.submit(() -> refreshAfter(start, base, "A"));
            var revoke = workers.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); return authorizations.revoke("sid"); });
            start.countDown(); refresh.get(10, TimeUnit.SECONDS); revoke.get(10, TimeUnit.SECONDS);
        }
        for (String access : List.of("access-1", "access-A")) assertTrue(authorizations.resolveAccessToken(access, "sid").isEmpty());
        for (String refresh : List.of("refresh-1", "refresh-A")) assertNull(authorizations.findByToken(refresh, OAuth2TokenType.REFRESH_TOKEN));
    }

    @Test
    void repeatedRefreshNeverExtendsRootDeadlineAndOversizedTokenFails() {
        authorizations.save(authorization("sid", 2L, "access-0", "refresh-0"));
        for (int i = 1; i <= 7; i++) {
            var base = authorizations.findByToken("refresh-" + (i - 1), OAuth2TokenType.REFRESH_TOKEN);
            authorizations.save(renew(base, "access-" + i, "refresh-" + i));
            assertEquals(cutoff, authorizations.session("sid").orElseThrow().getExpiresAt());
            assertEquals(cutoff.getEpochSecond(), ((Number) authorizations.findById("sid").getAttribute(AbsoluteTokenExpiry.ATTRIBUTE)).longValue());
        }
        var base = authorizations.findByToken("refresh-7", OAuth2TokenType.REFRESH_TOKEN);
        var oversized = OAuth2Authorization.from(base).refreshToken(new OAuth2RefreshToken("overflow", issued, cutoff.plusSeconds(1))).build();
        assertThrows(OAuth2AuthenticationException.class, () -> authorizations.save(oversized));
        assertNotNull(authorizations.findByToken("refresh-7", OAuth2TokenType.REFRESH_TOKEN));
        assertNull(authorizations.findByToken("overflow", OAuth2TokenType.REFRESH_TOKEN));
    }

    @Test
    void reusedRefreshRetainsOneFamilyButRevocationStillBlocksIt() {
        authorizations.save(authorization("sid", 2L, "access-1", "shared-refresh"));
        var base = authorizations.findByToken("shared-refresh", OAuth2TokenType.REFRESH_TOKEN);
        authorizations.save(renew(base, "access-2", "shared-refresh"));
        assertNotNull(authorizations.findByToken("shared-refresh", OAuth2TokenType.REFRESH_TOKEN));
        authorizations.revoke("sid");
        assertNull(authorizations.findByToken("shared-refresh", OAuth2TokenType.REFRESH_TOKEN));
    }

    @Test
    void consumedAuthorizationCodeCannotBeRedeemedAgain() {
        var code = new OAuth2AuthorizationCode("code", issued, cutoff);
        var before = OAuth2Authorization.from(authorization("sid", 2L, null, null)).token(code).build();
        authorizations.save(before);
        var read = authorizations.findByToken("code", new OAuth2TokenType(OAuth2ParameterNames.CODE));
        assertNotNull(read);
        var after = OAuth2Authorization.from(renew(read, "access", "refresh"))
                .token(code, metadata -> metadata.put(OAuth2Authorization.Token.INVALIDATED_METADATA_NAME, true)).build();
        authorizations.save(after);
        assertNull(authorizations.findByToken("code", new OAuth2TokenType(OAuth2ParameterNames.CODE)));
        assertThrows(OAuth2AuthenticationException.class, () -> authorizations.save(renew(read, "duplicate-access", "duplicate-refresh")));
        assertTrue(authorizations.resolveAccessToken("duplicate-access", "sid").isEmpty());
    }

    @Test
    void reconciliationPreservesPendingConfidentialCodeForSingleExchangeAndRefresh() {
        String sid = "code-session";
        String redirect = client.getRedirectUris().iterator().next();
        Instant codeExpiry = cutoff.minusSeconds(30);
        var request = OAuth2AuthorizationRequest.authorizationCode().authorizationUri("https://example.test/oauth2/authorize")
                .clientId(client.getClientId()).redirectUri(redirect).scopes(Set.of("system")).state("fixture-state").build();
        authorizations.save(OAuth2Authorization.from(authorization(sid, 2L, null, null))
                .attribute(OAuth2AuthorizationRequest.class.getName(), request)
                .token(new OAuth2AuthorizationCode("confidential-code", issued, codeExpiry)).build());
        var codeType = new OAuth2TokenType(OAuth2ParameterNames.CODE);
        var pending = authorizations.findByToken("confidential-code", codeType);
        assertNotNull(pending);
        long pendingVersion = pending.getAttribute(LedgerAuthorizations.VERSION);

        reconciler().reconcile();

        var kept = authorizations.findByToken("confidential-code", codeType);
        assertNotNull(kept);
        long keptVersion = kept.getAttribute(LedgerAuthorizations.VERSION);
        assertEquals(pendingVersion, keptVersion);
        assertTrue(authorizations.session(sid).isEmpty());
        var scheduled = ledger.transaction(tx -> tx.findAfter(LedgerTable.OUTBOX,
                Map.of(LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue()), null, 10, false));
        assertEquals(1, scheduled.size());
        assertEquals(codeExpiry, Instant.parse(scheduled.getFirst().fields().get(LedgerField.AVAILABLE_AT)));

        OAuth2TokenGenerator<OAuth2Token> tokens = context -> {
            if (OAuth2TokenType.ACCESS_TOKEN.equals(context.getTokenType()))
                return new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, UUID.randomUUID().toString(), issued, cutoff, Set.of("system"));
            if (OAuth2TokenType.REFRESH_TOKEN.equals(context.getTokenType()))
                return new OAuth2RefreshToken(UUID.randomUUID().toString(), issued, cutoff);
            return null;
        };
        var settings = AuthorizationServerSettings.builder().issuer("https://example.test").build();
        AuthorizationServerContextHolder.setContext(new AuthorizationServerContext() {
            @Override public String getIssuer() { return settings.getIssuer(); }
            @Override public AuthorizationServerSettings getAuthorizationServerSettings() { return settings; }
        });
        try {
            var registered = new OAuth2ClientAuthenticationToken(client, ClientAuthenticationMethod.CLIENT_SECRET_BASIC, null);
            var exchange = new InOAuth2AuthorizationCodeAuthenticationProvider(authorizations, tokens);
            var codeRequest = new OAuth2AuthorizationCodeAuthenticationToken("confidential-code", registered, redirect, Map.of());
            var issuedTokens = (OAuth2AccessTokenAuthenticationToken) exchange.authenticate(codeRequest);
            assertNotNull(issuedTokens.getRefreshToken());
            authorizations.revokeObserved(sid, pendingVersion);
            assertTrue(authorizations.resolveAccessToken(issuedTokens.getAccessToken().getTokenValue(), sid).isPresent());
            assertThrows(OAuth2AuthenticationException.class, () -> exchange.authenticate(codeRequest));

            var refresh = new OAuth2RefreshTokenAuthenticationProvider(authorizations, tokens);
            var oldRefresh = new OAuth2RefreshTokenAuthenticationToken(issuedTokens.getRefreshToken().getTokenValue(), registered, Set.of(), Map.of());
            var rotated = (OAuth2AccessTokenAuthenticationToken) refresh.authenticate(oldRefresh);
            assertNotEquals(issuedTokens.getRefreshToken().getTokenValue(), rotated.getRefreshToken().getTokenValue());
            assertThrows(OAuth2AuthenticationException.class, () -> refresh.authenticate(oldRefresh));
            assertTrue(authorizations.resolveAccessToken(rotated.getAccessToken().getTokenValue(), sid).isPresent());
            assertEquals(cutoff, authorizations.session(sid).orElseThrow().getExpiresAt());
            assertNull(authorizations.findByToken("confidential-code", codeType));
        } finally {
            AuthorizationServerContextHolder.resetContext();
        }
    }

    @Test
    void reconciliationRevokesPendingCodeWhenItsRootDeadlinePasses() {
        String sid = "expired-root";
        authorizations.save(OAuth2Authorization.from(authorization(sid, 2L, null, null))
                .token(new OAuth2AuthorizationCode("root-bound-code", issued, cutoff)).build());
        ledger.transaction(tx -> {
            var session = tx.read(LedgerTable.SESSION, sid, false).orElseThrow();
            var root = tx.read(LedgerTable.CONTEXT, session.fields().get(LedgerField.ROOT_ID), true).orElseThrow();
            assertTrue(tx.compareAndSet(LedgerTable.CONTEXT, root.version(), new LedgerEntry(root.id(),
                    root.version() + 1, tx.now().minusSeconds(1), root.payload(), root.fields())));
            return null;
        });

        reconciler().reconcile();

        assertNull(authorizations.findById(sid));
        assertNull(authorizations.findByToken("root-bound-code", new OAuth2TokenType(OAuth2ParameterNames.CODE)));
    }

    @Test
    void scopedUserRevocationBlocksStaleRefreshWithoutCrossingTenant() {
        authorizations.save(authorization("tenant-2", 2L, "access-2", "refresh-2"));
        authorizations.save(authorization("tenant-3", 3L, "access-3", "refresh-3"));
        var stale = authorizations.findByToken("refresh-2", OAuth2TokenType.REFRESH_TOKEN);
        assertEquals(1, authorizations.revokeUser(2L, null, 1L).size());
        assertTrue(authorizations.resolveAccessToken("access-2", "tenant-2").isEmpty());
        assertTrue(authorizations.resolveAccessToken("access-3", "tenant-3").isPresent());
        assertThrows(OAuth2AuthenticationException.class, () -> authorizations.save(renew(stale, "stale", "stale-rt")));
        authorizations.save(authorization("fresh-tenant-2", 2L, "fresh", "fresh-rt"));
        assertTrue(authorizations.resolveAccessToken("fresh", "fresh-tenant-2").isPresent());
    }

    @Test
    void stateIndexRequiresExactCurrentState() {
        var initial = OAuth2Authorization.from(authorization("sid", 2L, "access", null))
                .attribute(OAuth2ParameterNames.STATE, "state-one").build();
        authorizations.save(initial);
        assertNotNull(authorizations.findByToken("state-one", new OAuth2TokenType(OAuth2ParameterNames.STATE)));
        var changed = OAuth2Authorization.from(authorizations.findById("sid")).attribute(OAuth2ParameterNames.STATE, "state-two").build();
        authorizations.save(changed);
        assertNull(authorizations.findByToken("state-one", new OAuth2TokenType(OAuth2ParameterNames.STATE)));
        assertNotNull(authorizations.findByToken("state-two", new OAuth2TokenType(OAuth2ParameterNames.STATE)));
    }

    private boolean refreshAfter(CountDownLatch start, OAuth2Authorization base, String suffix) throws Exception {
        assertTrue(start.await(10, TimeUnit.SECONDS));
        try { authorizations.save(renew(base, "access-" + suffix, "refresh-" + suffix)); return true; }
        catch (OAuth2AuthenticationException conflict) { return false; }
    }
    private String prepareBffOperation() {
        String id = UUID.randomUUID().toString();
        ledger.transaction(tx -> {
            String binding = tx.digest("bff-binding:tenant-admin", "binding");
            tx.insert(LedgerTable.BINDING, new LedgerEntry(binding, 0, cutoff, "{}", Map.of(LedgerField.SLOT_EPOCH, "0")));
            var value = new LoginTransaction(); value.setTransactionId(id); value.setStage(BffLoginStage.AUTHENTICATING);
            var data = new LedgerOperationData(); data.setTransactionJson(new LedgerBffCodec().encode(value)); data.setSessionTtlSeconds(120);
            tx.insert(LedgerTable.OPERATION, new LedgerEntry(id, 0, cutoff, new LedgerOperationCodec().encode(data),
                    Map.of(LedgerField.CLIENT_ID, "client", LedgerField.BINDING_DIGEST, binding, LedgerField.STATUS, BffLoginStage.AUTHENTICATING.getValue(), LedgerField.LEASE_FENCE, "0")));
            return null;
        });
        return id;
    }
    private LedgerAuthorizations service(Set<String> bff) {
        return new LedgerAuthorizations(ledger, new LedgerAuthorizationCodec(clients), clients,
                mock(AuthenticatedMemberBinder.class), user -> SessionConcurrencyRule.unlimited(), bff);
    }
    private LedgerReconciler reconciler() {
        return new LedgerReconciler(ledger, authorizations, mock(LedgerBffTransactions.class),
                new LedgerAuthorizationCodec(clients), mock(LedgerMutationFences.class),
                mock(LedgerAuditOutbox.class), mock(LedgerProjections.class));
    }
    private OAuth2Authorization authorization(String sid, Long tenant, String access, String refresh) {
        var identity = new AuthorizationContext(AuthorizationDomain.TENANT, tenant.toString(), "1", "100" + tenant);
        var user = InUser.stateless(1L, tenant, "client", "0", "0", "account", List.of(), List.of(11L, 12L), Map.of())
                .toBuilder().authorizationContext(identity).build();
        var principal = UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
        var builder = OAuth2Authorization.withRegisteredClient(client).id(sid).principalName("account")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).authorizedScopes(Set.of("system"))
                .attribute(Principal.class.getName(), principal).attribute(AbsoluteTokenExpiry.ATTRIBUTE, cutoff.getEpochSecond());
        if (access != null) builder.token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, access, issued, cutoff, Set.of("system")));
        if (refresh != null) builder.refreshToken(new OAuth2RefreshToken(refresh, issued, cutoff));
        return builder.build();
    }
    private OAuth2Authorization renew(OAuth2Authorization base, String access, String refresh) {
        return OAuth2Authorization.from(base).token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, access, issued, cutoff, Set.of("system")))
                .refreshToken(new OAuth2RefreshToken(refresh, issued, cutoff)).build();
    }

    private void passwordRequest(OAuth2Authorization initial, String kind) {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        UsernamePasswordAuthenticationToken principal = initial.getAttribute(Principal.class.getName());
        var user = (InUser) principal.getPrincipal();
        var admission = new LedgerCredentialAdmission(ledger);
        var proof = admission.capture(user);
        assertThrows(org.springframework.security.authentication.BadCredentialsException.class,
                () -> admission.verifiedPassword(user, proof));
        var withMeta = user.toBuilder().meta(Map.of(CredentialGrace.META, kind +
                "|2020-01-01T00:00:00.123456Z|" + "b".repeat(64) + "|-")).build();
        admission.verifiedPassword(withMeta, proof);
    }

    @Test void lostRepliesUseSameReservationAndRestartResolvesWithoutIssuingAgain() {
        var peer = mock(SecurityMutationTransport.class);
        var attempted = new java.util.ArrayList<CredentialGrace.Request>();
        var outcomes = new java.util.ArrayList<CredentialGrace.Resolution>();
        Mockito.when(peer.reserve(Mockito.any())).thenAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            CredentialGrace.Request request = call.getArgument(0);
            attempted.add(request);
            if (attempted.size() == 1) throw new org.springframework.dao.DataAccessResourceFailureException("reply lost");
            return new CredentialGrace.Reply(request.digest(), "RESERVED");
        });
        Mockito.when(peer.resolve(Mockito.any())).thenAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            CredentialGrace.Resolution outcome = call.getArgument(0);
            outcomes.add(outcome);
            if (outcomes.size() == 1) throw new org.springframework.dao.DataAccessResourceFailureException("reply lost");
            return new CredentialGrace.Reply(outcome.request().digest(), "USED");
        });
        authorizations.setGrace(new LedgerPasswordGrace(ledger, peer));
        var initial = authorization("grace-sid", 2L, "first", "refresh");
        try {
            passwordRequest(initial, "reserve");
            assertThrows(org.springframework.dao.DataAccessException.class, () -> authorizations.save(initial));
            assertNull(authorizations.findById("grace-sid"));
            authorizations.save(initial);
        } finally { RequestContextHolder.resetRequestAttributes(); }
        assertEquals(2, attempted.size());
        assertEquals(attempted.getFirst(), attempted.getLast());
        authorizations = service(Set.of());
        authorizations.setGrace(new LedgerPasswordGrace(ledger, peer));
        reconciler().reconcile();
        assertEquals("ACTIVATED", outcomes.getFirst().outcome());
        var id = LedgerPasswordGrace.PREFIX + attempted.getFirst().operation();
        ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.OUTBOX, id, true).orElseThrow();
            var fields = new java.util.EnumMap<>(row.fields());
            fields.put(LedgerField.AVAILABLE_AT, tx.now().minusSeconds(1).toString());
            return tx.compareAndSet(LedgerTable.OUTBOX, row.version(), new LedgerEntry(id, row.version()+1, null, row.payload(), fields));
        });
        reconciler().reconcile();
        assertEquals(2, outcomes.size());
        assertEquals(outcomes.getFirst(), outcomes.getLast());
        assertEquals("DONE", ledger.transaction(tx -> tx.read(LedgerTable.OUTBOX, id, false).orElseThrow().fields().get(LedgerField.STATUS)));
        var current = authorizations.findById("grace-sid");
        authorizations.save(renew(current, "second", "next"));
        assertEquals(2, attempted.size());
    }

    @Test void ordinaryLoginNeverContactsGraceServiceAndChangedEpochRollsBackActivation() {
        var peer = mock(SecurityMutationTransport.class);
        authorizations.setGrace(new LedgerPasswordGrace(ledger, peer));
        var current = authorization("normal", 2L, "current", "normal-refresh");
        try {
            passwordRequest(current, "current");
            authorizations.save(current);
            Mockito.verifyNoInteractions(peer);
            var expired = authorization("denied", 2L, "expired", "old-refresh");
            passwordRequest(expired, "reserve");
            Mockito.when(peer.reserve(Mockito.any())).thenAnswer(call -> {
                CredentialGrace.Request req = call.getArgument(0);
                new LedgerCredentialAdmission(ledger).fence(1L, "0", true);
                return new CredentialGrace.Reply(req.digest(), "RESERVED");
            });
            assertThrows(org.springframework.security.authentication.BadCredentialsException.class, () -> authorizations.save(expired));
            assertNull(authorizations.findById("denied"));
        } finally { RequestContextHolder.resetRequestAttributes(); }
    }

    @Test void timeoutFencesLateActivationBeforeAbortCanBeSent() {
        var service = new LedgerPasswordGrace(ledger, mock(SecurityMutationTransport.class));
        var request = CredentialGrace.Request.create("a".repeat(64), 1, Instant.EPOCH.toString(), 0,
                "b".repeat(64), Instant.now().plusSeconds(15));
        var key = "grace:" + request.operation();
        var payload = new LedgerBffCodec().encode(Map.of("schemaVersion", 1, "request", request, "binding", "fixed", "state", "WAITING"));
        var row = new LedgerEntry(key, 0, null, payload, Map.of(LedgerField.OPERATION_ID, "login",
                LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue(), LedgerField.ATTEMPTS, "0",
                LedgerField.LEASE_FENCE, "0", LedgerField.AVAILABLE_AT, request.deadline()));
        var claimed = ledger.transaction(tx -> {
            assertTrue(tx.insert(LedgerTable.OUTBOX, row));
            return LedgerReconciler.claimLocked(tx, row, Instant.parse(request.deadline()));
        });
        assertTrue(claimed.payload().contains("ABORTED"));
        assertTrue(service.deliver(claimed.payload()).isAfter(Instant.parse(request.deadline())));
        assertThrows(org.springframework.security.authentication.BadCredentialsException.class, () ->
                ledger.transaction(tx -> {
                    LedgerPasswordGrace.activate(tx, "reserve|" + Instant.EPOCH + "|" + request.policy() + "|-",
                            new LedgerPasswordGrace.Ticket(key, request, 1), "root", 1);
                    return null;
                }));
    }
}
