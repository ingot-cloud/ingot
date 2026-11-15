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
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.bff.LoginTransaction;
import com.ingot.framework.commons.model.bff.BffLoginStage;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.authentication.AuthenticatedMemberBinder;
import com.ingot.framework.security.oauth2.server.authorization.session.concurrency.SessionConcurrencyRule;
import com.ingot.framework.security.oauth2.server.authorization.token.AbsoluteTokenExpiry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.client.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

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
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN).redirectUri("https://example.test/callback").scope("system").build();
        clients = new InMemoryRegisteredClientRepository(client);
        authorizations = service(Set.of());
        issued = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        cutoff = issued.plusSeconds(120);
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
}
