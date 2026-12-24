package com.ingot.cloud.auth.web.inner;

import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import com.ingot.cloud.auth.config.OrganizationJwtDecoder;
import com.ingot.cloud.auth.ledger.*;
import com.ingot.framework.commons.constants.BffConstants;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.utils.SessionAuthoritySignature;
import com.ingot.framework.security.oauth2.jwt.JwtClaimNamesExtension;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 审计查询的 BFF 调用须同时具备服务签名、实际在线令牌和已交付的应用绑定。 */
class BffAccessAuthorityTest {
    private static final String SECRET = Base64.getEncoder().encodeToString(new byte[32]);
    private final AuthorityAccessProof proof = new AuthorityAccessProof("test-token", "current");
    private final OrganizationJwtDecoder decoder = mock(OrganizationJwtDecoder.class);
    private final LedgerAuthorizations authorizations = mock(LedgerAuthorizations.class);
    private final JdbcSecurityLedger ledger = mock(JdbcSecurityLedger.class);
    private final LedgerBffSettings settings = new LedgerBffSettings(Map.of(
            BffConstants.APP_PLATFORM, new LedgerBffSettings.App("platform-client", AuthorizationDomain.PLATFORM),
            BffConstants.APP_TENANT, new LedgerBffSettings.App("tenant-client", AuthorizationDomain.TENANT)), 2, 60, 30, 600);

    private InnerSessionAuthorityAPI api(AuthorityServiceRole role) {
        var properties = new AuthorityServiceProperties();
        properties.setCallers(Map.of("caller", new AuthorityServiceProperties.Caller(SECRET, role)));
        when(ledger.onlineTransaction(any())).thenAnswer(call -> call.getArgument(0, Supplier.class).get());
        var bff = new LedgerBffTransactions(ledger, authorizations, null, null, null, settings);
        return new InnerSessionAuthorityAPI(new AuthorityServiceVerifier(properties), bff, authorizations, decoder, ledger);
    }

    private MockHttpServletRequest signed() {
        var request = new MockHttpServletRequest("POST", SessionAuthorityConstants.RESOLVE_ACCESS);
        var time = Instant.now().toString();
        request.addHeader(SessionAuthorityConstants.KEY_ID_HEADER, "caller");
        request.addHeader(SessionAuthorityConstants.SIGNED_AT_HEADER, time);
        request.addHeader(SessionAuthorityConstants.SIGNATURE_HEADER,
                SessionAuthoritySignature.sign(SECRET, "caller", time, "POST", request.getRequestURI(), proof));
        return request;
    }

    private OnlineToken online(String appId) {
        var app = settings.apps().get(appId);
        var tenant = app.domain() == AuthorizationDomain.TENANT;
        var jwt = Jwt.withTokenValue(proof.accessToken()).header("alg", "RS256")
                .claim(JwtClaimNamesExtension.SID, proof.sid()).claim(JwtClaimNamesExtension.ID, 11L)
                .audience(java.util.List.of(app.clientId()));
        if (tenant) jwt.claim(JwtClaimNamesExtension.TENANT, 7L);
        when(decoder.decode(proof.accessToken())).thenReturn(jwt.build());
        var online = OnlineToken.builder().sid(proof.sid()).userId(11L).tenantId(tenant ? 7L : null)
                .clientId(app.clientId()).authorizationContext(new AuthorizationContext(app.domain(), tenant ? "7" : null, "11", "22"))
                .sessionBinding(new FileSession.Binding(appId, "1", tenant ? "context" : null)).build();
        when(authorizations.resolveAccessToken(proof.accessToken(), proof.sid())).thenReturn(Optional.of(online));
        return online;
    }

    @Test void bffCanResolveBothRegisteredDomains() {
        var api = api(AuthorityServiceRole.BFF);
        for (String app : settings.apps().keySet()) {
            var token = online(app);
            var identity = api.access(proof, signed()).getData();
            assertEquals(token.getAuthorizationContext(), identity.context());
            assertEquals(token.getSessionBinding(), identity.sessionBinding());
        }
    }

    @Test void bffCannotResolveUndeliveredUnknownOrMismatchedSessions() {
        var api = api(AuthorityServiceRole.BFF);
        var token = online(BffConstants.APP_PLATFORM);
        token.setSessionBinding(null);
        assertRejected(api);
        token.setSessionBinding(new FileSession.Binding("unknown", "1", null));
        assertRejected(api);
        token.setSessionBinding(new FileSession.Binding(BffConstants.APP_TENANT, "1", "context"));
        assertRejected(api);
        token.setSessionBinding(new FileSession.Binding(BffConstants.APP_PLATFORM, "1", null));
        token.setAuthorizationContext(new AuthorizationContext(AuthorizationDomain.TENANT, "7", "11", "22"));
        assertRejected(api);
        token.setAuthorizationContext(null);
        assertRejected(api);
    }

    private void assertRejected(InnerSessionAuthorityAPI api) {
        var error = assertThrows(BizException.class, () -> api.access(proof, signed()));
        assertEquals(BffErrorCode.IDENTITY_UNAVAILABLE.getCode(), error.getCode());
    }

    @Test void unsignedRequestsNeverReadTheLedger() {
        var api = api(AuthorityServiceRole.BFF);
        assertThrows(BizException.class, () -> api.access(proof, new MockHttpServletRequest()));
        verifyNoInteractions(ledger, decoder, authorizations);
    }

    @Test void bffStillRequiresCurrentTokenAndMatchingJwtIdentity() {
        var api = api(AuthorityServiceRole.BFF);
        var token = online(BffConstants.APP_PLATFORM);
        token.setUserId(99L);
        var error = assertThrows(BizException.class, () -> api.access(proof, signed()));
        assertEquals(BffErrorCode.TOKEN_INVALID.getCode(), error.getCode());
        when(authorizations.resolveAccessToken(proof.accessToken(), proof.sid())).thenReturn(Optional.empty());
        assertNull(api.access(proof, signed()).getData());
    }

    @ParameterizedTest
    @EnumSource(value = AuthorityServiceRole.class, names = {"RESOURCE", "GATEWAY"})
    void existingResourceRolesDoNotRequireBffBinding(AuthorityServiceRole role) {
        var api = api(role);
        online(BffConstants.APP_PLATFORM).setSessionBinding(null);
        assertNotNull(api.access(proof, signed()).getData());
    }
}
