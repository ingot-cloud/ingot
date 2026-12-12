package com.ingot.cloud.auth.ledger;

import java.security.Principal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.commons.model.security.SessionConcurrencyDimension;
import com.ingot.framework.commons.model.security.SessionOverflowStrategy;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.authentication.AuthenticatedMemberBinder;
import com.ingot.framework.security.oauth2.server.authorization.session.concurrency.SessionConcurrencyRule;
import com.ingot.framework.security.oauth2.server.authorization.token.AbsoluteTokenExpiry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.authentication.*;
import org.springframework.security.oauth2.server.authorization.client.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * <p>真实MySQL验证标准撤销的固定sid边界、全部AT失效及并发新身份隔离。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerTokenRevocationIntegrationTest extends LedgerMysqlFixture {
    private RegisteredClient client;
    private LedgerAuthorizations authorizations;
    private Instant issued;
    private Instant cutoff;
    private InUser user;

    @BeforeEach
    void prepare() {
        client = RegisteredClient.withId("registered").clientId("client")
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                .redirectUri("https://example.test/callback").scope("system").build();
        authorizations = new LedgerAuthorizations(ledger, new LedgerAuthorizationCodec(new InMemoryRegisteredClientRepository(client)),
                new InMemoryRegisteredClientRepository(client), mock(AuthenticatedMemberBinder.class),
                ignored -> SessionConcurrencyRule.unlimited(), Set.of());
        issued = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        cutoff = issued.plusSeconds(120);
        user = InUser.stateless(1L, 2L, "client", "0", UserTypeEnum.ADMIN.getValue(), "account", List.of(), List.of(), Map.of())
                .toBuilder().authorizationContext(new AuthorizationContext(AuthorizationDomain.TENANT, "2", "1", "1002")).build();
    }

    @Test
    void reconnectRetainsRefreshButSnapshotPromotionRejectsAllOldTokens() {
        authorizations.save(authorization("old", "at", "rt"));
        ledger = store(INCARNATION, true);
        prepare();
        assertTrue(authorizations.resolveAccessToken("at", "old").isPresent());
        assertNotNull(authorizations.findByToken("rt", OAuth2TokenType.REFRESH_TOKEN));

        ledger = store(java.util.UUID.randomUUID().toString(), true);
        ledger.prepareRestoredIncarnation(INCARNATION);
        ledger.promotePrepared();
        prepare();
        denied("old", List.of("at"), List.of("rt"));
        authorizations.save(authorization("fresh", "fresh-at", "fresh-rt"));
        assertNotNull(authorizations.findByToken("fresh-rt", OAuth2TokenType.REFRESH_TOKEN));
        revoke("fresh-rt");
        denied("fresh", List.of("fresh-at"), List.of("fresh-rt"));
    }

    @Test
    void standardRefreshRevocationClosesAllCredentialsWithoutSavingAnInactiveSnapshot() {
        authorizations.save(authorization("old", "at", "rt"));
        revoke("rt");
        denied("old", List.of("at"), List.of("rt"));
        assertNull(authorizations.findById("old"));
    }

    @Test
    void consumedRefreshStillRevokesItsFamilyIncludingEarlierLegitimateAccess() {
        authorizations.save(authorization("old", "at-1", "rt-1"));
        authorizations.save(renew(authorizations.findByToken("rt-1", OAuth2TokenType.REFRESH_TOKEN)));
        assertTrue(authorizations.resolveAccessToken("at-1", "old").isPresent());
        revoke("rt-1");
        denied("old", List.of("at-1", "at-2"), List.of("rt-1", "rt-2"));
    }

    @Test
    void refreshRevocationWorksWhenAccessHasNaturallyExpired() {
        var original = OAuth2Authorization.from(authorization("old", "expired", "rt"))
                .token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "expired",
                        issued.minusSeconds(60), issued.minusSeconds(1), Set.of("system"))).build();
        authorizations.save(original);
        assertNotNull(authorizations.findByToken("rt", OAuth2TokenType.REFRESH_TOKEN));
        revoke("rt");
        denied("old", List.of("expired"), List.of("rt"));
    }

    @Test
    void repeatedAndUnknownRevocationDoNotChangeOtherRootsOrAddAuditTasks() {
        authorizations.save(authorization("old", "old-at", "old-rt"));
        authorizations.save(authorization("fresh", "fresh-at", "fresh-rt"));
        revoke("old-rt");
        int tasks = jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox", Integer.class);
        revoke("old-rt"); revoke("unknown");
        assertEquals(tasks, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox", Integer.class));
        assertTrue(authorizations.resolveAccessToken("fresh-at", "fresh").isPresent());
        assertNotNull(authorizations.findByToken("fresh-rt", OAuth2TokenType.REFRESH_TOKEN));
    }

    @Test
    void authenticatedOtherClientCannotRevokeEvenAnAlreadyConsumedRefresh() {
        authorizations.save(authorization("old", "at-1", "rt-1"));
        authorizations.save(renew(authorizations.findByToken("rt-1", OAuth2TokenType.REFRESH_TOKEN)));
        var other = RegisteredClient.withId("other-registered").clientId("other-client")
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN).build();
        var error = assertThrows(OAuth2AuthenticationException.class, () -> revoke("rt-1", other));
        assertEquals(OAuth2ErrorCodes.INVALID_CLIENT, error.getError().getErrorCode());
        assertTrue(authorizations.resolveAccessToken("at-2", "old").isPresent());
        assertNotNull(authorizations.findByToken("rt-2", OAuth2TokenType.REFRESH_TOKEN));
    }

    @Test
    void revocationRacingRefreshLeavesNeitherOriginalNorSuccessorUsable() throws Exception {
        authorizations.save(authorization("old", "at-1", "rt-1"));
        var base = authorizations.findByToken("rt-1", OAuth2TokenType.REFRESH_TOKEN);
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var refreshed = workers.submit(() -> {
                assertTrue(start.await(10, TimeUnit.SECONDS));
                try { authorizations.save(renew(base)); } catch (OAuth2AuthenticationException revoked) { }
                return null;
            });
            var revoked = workers.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); revoke("rt-1"); return null; });
            start.countDown(); refreshed.get(10, TimeUnit.SECONDS); revoked.get(10, TimeUnit.SECONDS);
        }
        denied("old", List.of("at-1", "at-2"), List.of("rt-1", "rt-2"));
    }

    @Test
    void revocationRacingFreshLoginNeverClosesTheNewRoot() throws Exception {
        authorizations.save(authorization("old", "old-at", "old-rt"));
        var stale = authorizations.findByToken("old-rt", OAuth2TokenType.REFRESH_TOKEN);
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var login = workers.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); authorizations.save(authorization("fresh", "fresh-at", "fresh-rt")); return null; });
            var revoke = workers.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); revoke("old-rt"); return null; });
            start.countDown(); login.get(10, TimeUnit.SECONDS); revoke.get(10, TimeUnit.SECONDS);
        }
        assertThrows(OAuth2AuthenticationException.class, () -> authorizations.save(renew(stale)));
        denied("old", List.of("old-at", "at-2"), List.of("old-rt", "rt-2"));
        assertTrue(authorizations.resolveAccessToken("fresh-at", "fresh").isPresent());
        assertEquals(cutoff, authorizations.session("fresh").orElseThrow().getExpiresAt());
    }

    @Test
    void oldFamilyCannotCloseAnotherSidWhichNowOccupiesTheSameRoot() {
        authorizations.save(authorization("old", "old-at", "old-rt"));
        String root = authorizations.findById("old").getAttribute(LedgerAuthorizations.ROOT);
        authorizations.save(OAuth2Authorization.from(authorization("replacement", "new-at", "new-rt"))
                .attribute(LedgerAuthorizations.ROOT, root).attribute(LedgerAuthorizations.GENERATION, 1L).build());
        revoke("old-rt");
        assertTrue(authorizations.resolveAccessToken("new-at", "replacement").isPresent());
        assertNotNull(authorizations.findByToken("new-rt", OAuth2TokenType.REFRESH_TOKEN));
        assertEquals(cutoff, authorizations.session("replacement").orElseThrow().getExpiresAt());
    }

    @Test
    void credentialFenceDoesNotPreventRevocationAndIsNeverReleasedByIt() {
        var admission = new LedgerCredentialAdmission(ledger);
        var proof = admission.capture(user);
        authorizations.save(OAuth2Authorization.from(authorization("old", "at", "rt"))
                .attribute(LedgerCredentialAdmission.PROOF_ATTRIBUTE, proof).build());
        admission.fence(user.getId(), user.getUserType(), true);
        var before = ledger.transaction(tx -> tx.read(LedgerTable.SCOPE, proof.keySet().iterator().next(), false).orElseThrow());
        revoke("rt");
        assertThrows(BadCredentialsException.class, () -> admission.capture(user));
        var after = ledger.transaction(tx -> tx.read(LedgerTable.SCOPE, before.id(), false).orElseThrow());
        assertEquals(before, after);
        denied("old", List.of("at"), List.of("rt"));
    }

    @Test
    void accessOnlyRevocationPersistsWithoutAnyRemainingActiveToken() {
        authorizations.save(authorization("old", "at-only", null));
        revoke("at-only"); revoke("at-only");
        assertTrue(authorizations.resolveAccessToken("at-only", "old").isEmpty());
        assertTrue(authorizations.candidate("old", "at-only").isEmpty());
        assertNull(authorizations.findById("old"));
        assertTrue(authorizations.session("old").isEmpty());
        var snapshot = ledger.transaction(tx -> tx.read(LedgerTable.SESSION, "old", false).orElseThrow());
        assertTrue(new LedgerAuthorizationCodec(new InMemoryRegisteredClientRepository(client)).decode(snapshot.payload()).authorization().getAccessToken().isInvalidated());
    }

    @Test
    void revokedSoleAccessReleasesSingleRejectPolicySlotWithoutExtendingExpiry() {
        singleRejectPolicy();
        authorizations.save(authorization("old", "at-only", null));
        assertThrows(OAuth2AuthenticationException.class, () -> authorizations.save(authorization("fresh", "fresh-at", null)));
        revoke("at-only");
        assertDoesNotThrow(() -> authorizations.save(authorization("fresh", "fresh-at", null)));
        revoke("at-only");
        assertTrue(authorizations.resolveAccessToken("fresh-at", "fresh").isPresent());
        assertEquals(cutoff, authorizations.session("fresh").orElseThrow().getExpiresAt());
        var old = ledger.transaction(tx -> tx.read(LedgerTable.SESSION, "old", false).orElseThrow());
        var root = ledger.transaction(tx -> tx.read(LedgerTable.CONTEXT, old.fields().get(LedgerField.ROOT_ID), false).orElseThrow());
        assertEquals(LedgerLifecycle.REVOKED.getValue(), root.fields().get(LedgerField.STATUS));
        assertEquals(cutoff, old.expiresAt()); assertEquals(cutoff, root.expiresAt());
    }

    @Test
    void otherHistoricalAccessKeepsSlotUntilTheLastUsableCredentialIsRevoked() {
        singleRejectPolicy();
        authorizations.save(authorization("old", "at-1", null));
        authorizations.save(OAuth2Authorization.from(authorizations.findById("old"))
                .token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "at-2", issued, cutoff, Set.of("system"))).build());
        revoke("at-2");
        assertTrue(authorizations.resolveAccessToken("at-1", "old").isPresent());
        assertThrows(OAuth2AuthenticationException.class, () -> authorizations.save(authorization("fresh", "fresh-at", null)));
        revoke("at-1");
        assertDoesNotThrow(() -> authorizations.save(authorization("fresh", "fresh-at", null)));
        assertTrue(authorizations.resolveAccessToken("fresh-at", "fresh").isPresent());
    }

    @Test
    void expiredRefreshDoesNotKeepARevokedAccessOnlySlotOccupied() {
        singleRejectPolicy();
        authorizations.save(OAuth2Authorization.from(authorization("old", "at", "expired-rt"))
                .refreshToken(new OAuth2RefreshToken("expired-rt", issued.minusSeconds(60), issued.minusSeconds(1))).build());
        revoke("at");
        assertTrue(authorizations.session("old").isEmpty());
        assertDoesNotThrow(() -> authorizations.save(authorization("fresh", "fresh-at", null)));
    }

    @Test
    void lateLastAccessRevocationCannotCloseAnotherSidOnTheSameRoot() {
        authorizations.save(authorization("old", "old-at", null));
        String root = authorizations.findById("old").getAttribute(LedgerAuthorizations.ROOT);
        authorizations.save(OAuth2Authorization.from(authorization("replacement", "new-at", null))
                .attribute(LedgerAuthorizations.ROOT, root).attribute(LedgerAuthorizations.GENERATION, 1L).build());
        revoke("old-at"); revoke("old-at");
        assertTrue(authorizations.resolveAccessToken("new-at", "replacement").isPresent());
        assertEquals(cutoff, authorizations.session("replacement").orElseThrow().getExpiresAt());
    }

    @Test
    void lastAccessRevocationRacingFreshLoginLeavesTheNewRootUsable() throws Exception {
        authorizations.save(authorization("old", "old-at", null));
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var login = workers.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); authorizations.save(authorization("fresh", "fresh-at", null)); return null; });
            var revoke = workers.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); revoke("old-at"); return null; });
            start.countDown(); login.get(10, TimeUnit.SECONDS); revoke.get(10, TimeUnit.SECONDS);
        }
        assertTrue(authorizations.resolveAccessToken("old-at", "old").isEmpty());
        assertTrue(authorizations.resolveAccessToken("fresh-at", "fresh").isPresent());
    }

    @Test
    void accessRevocationIsSelectiveAndRefreshMayStillIssueAnotherAccess() {
        authorizations.save(authorization("old", "at-1", "rt-1"));
        authorizations.save(renew(authorizations.findByToken("rt-1", OAuth2TokenType.REFRESH_TOKEN)));
        revoke("at-1");
        assertTrue(authorizations.resolveAccessToken("at-1", "old").isEmpty());
        assertTrue(authorizations.resolveAccessToken("at-2", "old").isPresent());
        revoke("at-2");
        var current = authorizations.findByToken("rt-2", OAuth2TokenType.REFRESH_TOKEN);
        assertNotNull(current);
        authorizations.save(OAuth2Authorization.from(current)
                .token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "at-3", issued, cutoff, Set.of("system")),
                        metadata -> metadata.put(OAuth2Authorization.Token.INVALIDATED_METADATA_NAME, false)).build());
        assertTrue(authorizations.resolveAccessToken("at-2", "old").isEmpty());
        assertTrue(authorizations.resolveAccessToken("at-3", "old").isPresent());
        assertEquals(cutoff, authorizations.session("old").orElseThrow().getExpiresAt());
    }

    private void revoke(String token) { revoke(token, client); }
    private void singleRejectPolicy() {
        var clients = new InMemoryRegisteredClientRepository(client);
        authorizations = new LedgerAuthorizations(ledger, new LedgerAuthorizationCodec(clients), clients,
                mock(AuthenticatedMemberBinder.class), ignored -> new SessionConcurrencyRule(1,
                SessionConcurrencyDimension.USER_CLIENT, SessionOverflowStrategy.REJECT, false), Set.of());
    }
    private void revoke(String token, RegisteredClient registered) {
        var principal = new OAuth2ClientAuthenticationToken(registered, ClientAuthenticationMethod.CLIENT_SECRET_BASIC, null);
        new LedgerTokenRevocationProvider(authorizations).authenticate(new OAuth2TokenRevocationAuthenticationToken(token, principal, null));
    }
    private void denied(String sid, List<String> access, List<String> refresh) {
        for (String token : access) assertTrue(authorizations.resolveAccessToken(token, sid).isEmpty());
        for (String token : refresh) assertNull(authorizations.findByToken(token, OAuth2TokenType.REFRESH_TOKEN));
    }
    private OAuth2Authorization authorization(String sid, String access, String refresh) {
        var principal = UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
        var builder = OAuth2Authorization.withRegisteredClient(client).id(sid).principalName(user.getUsername())
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).authorizedScopes(Set.of("system"))
                .attribute(Principal.class.getName(), principal).attribute(AbsoluteTokenExpiry.ATTRIBUTE, cutoff.getEpochSecond());
        if (access != null) builder.token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, access, issued, cutoff, Set.of("system")));
        if (refresh != null) builder.refreshToken(new OAuth2RefreshToken(refresh, issued, cutoff));
        return builder.build();
    }
    private OAuth2Authorization renew(OAuth2Authorization before) {
        return OAuth2Authorization.from(before)
                .token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "at-2", issued, cutoff, Set.of("system")))
                .refreshToken(new OAuth2RefreshToken("rt-2", issued, cutoff)).build();
    }
}
