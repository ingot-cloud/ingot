package com.ingot.cloud.auth.service.biz;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import com.ingot.cloud.auth.api.model.dto.TenantSessionProof;
import com.ingot.cloud.auth.config.OrganizationJwtDecoder;
import com.ingot.framework.commons.constants.InJwtClaimNames;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.*;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.oauth2.server.authorization.*;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.client.*;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/**
 * <p>使用真实 RSA 签名验证切换准入，覆盖过期、伪造、撤销、身份替换及存储故障。</p>
 * @author jy
 * @since 1.0.0
 */
class StrictOrganizationTokenVerifierTest {
    private static final String ISSUER = "https://auth.example.test";
    private static final String CLIENT = "in-bff-tenant";
    private static final String SID = "original-auth-session";
    private static JwtEncoder encoder;
    private static OrganizationJwtDecoder decoder;
    private OnlineTokenService sessions;
    private OAuth2AuthorizationService authorizations;
    private RegisteredClientRepository clients;
    private StrictOrganizationTokenVerifier verifier;
    private RegisteredClient client;
    private OnlineToken online;
    private String token;

    @BeforeAll static void keys() throws Exception {
        var key = new RSAKeyGenerator(2048).keyID("fixture-signing-key").generate();
        var source = new ImmutableJWKSet<com.nimbusds.jose.proc.SecurityContext>(new JWKSet(key));
        encoder = new NimbusJwtEncoder(source);
        decoder = new OrganizationJwtDecoder(source, AuthorizationServerSettings.builder().issuer(ISSUER).build());
    }

    @BeforeEach void setup() {
        sessions = mock(OnlineTokenService.class);
        authorizations = mock(OAuth2AuthorizationService.class);
        clients = mock(RegisteredClientRepository.class);
        verifier = new StrictOrganizationTokenVerifier(decoder, AuthorizationServerSettings.builder().issuer(ISSUER).build(),
                sessions, authorizations, clients);
        client = RegisteredClient.withId("tenant-client-record").clientId(CLIENT)
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).redirectUri("https://tenant.test/callback")
                .scope("system").build();
        online = OnlineToken.builder().sid(SID).userId(1L).tenantId(42L).clientId(CLIENT)
                .userType(UserTypeEnum.ADMIN.getValue()).expiresAt(Instant.now().plusSeconds(900))
                .authorizationContext(new AuthorizationContext(AuthorizationDomain.TENANT, "42", "1", "420")).build();
        token = sign(ISSUER, CLIENT, "42", Instant.now().minusSeconds(1), Instant.now().plusSeconds(600));
        when(sessions.getBySid(SID)).thenReturn(java.util.Optional.of(online));
        when(clients.findByClientId(CLIENT)).thenReturn(client);
        when(authorizations.findById(SID)).thenReturn(authorization(token));
    }

    @Test void verifiesSignedCurrentTokenAndCapsDeadline() {
        var proof = proof(token);
        assertSame(online, verifier.verify(proof));
        assertEquals(proof.notAfter(), verifier.deadline(proof, online));
        online.setExpiresAt(Instant.now().plusSeconds(10));
        assertEquals(online.getExpiresAt(), verifier.deadline(proof, online));
    }

    @Test void absentOrForgedProofCannotUseSidAlone() {
        assertThrows(BizException.class, () -> verifier.verify(null));
        assertThrows(BizException.class, () -> verifier.verify(proof("not-a-jwt")));
        String changed = token.substring(0, token.lastIndexOf('.') + 1) + "invalid-signature";
        assertThrows(BizException.class, () -> verifier.verify(proof(changed)));
        verifyNoInteractions(sessions);
    }

    @Test void expirationNbfIssuerAudienceAndTenantAreStrict() {
        for (String invalid : List.of(
                sign(ISSUER, CLIENT, "42", Instant.now().minusSeconds(600), Instant.now().minusSeconds(1)),
                sign(ISSUER, CLIENT, "42", Instant.now().plusSeconds(600), Instant.now().plusSeconds(1200)),
                sign("https://attacker.test", CLIENT, "42", Instant.now().minusSeconds(1), Instant.now().plusSeconds(600)),
                sign(ISSUER, "other-client", "42", Instant.now().minusSeconds(1), Instant.now().plusSeconds(600)),
                sign(ISSUER, CLIENT, "43", Instant.now().minusSeconds(1), Instant.now().plusSeconds(600)))) {
            assertThrows(BizException.class, () -> verifier.verify(proof(invalid)));
        }
        verifyNoInteractions(sessions);
    }

    @Test void revokedOrMismatchedOnlineIdentityCannotBeRecoveredFromJwt() {
        when(sessions.getBySid(SID)).thenReturn(java.util.Optional.empty());
        assertThrows(BizException.class, () -> verifier.verify(proof(token)));
        when(sessions.getBySid(SID)).thenReturn(java.util.Optional.of(online));
        online.setAuthorizationContext(new AuthorizationContext(AuthorizationDomain.TENANT, "42", "2", "421"));
        assertThrows(BizException.class, () -> verifier.verify(proof(token)));
    }

    @Test void validSignatureWithoutCurrentAuthorizationIsRejected() {
        when(authorizations.findById(SID)).thenReturn(null);
        assertThrows(BizException.class, () -> verifier.verify(proof(token)));
        when(authorizations.findById(SID)).thenReturn(authorization("another-access-token"));
        assertThrows(BizException.class, () -> verifier.verify(proof(token)));
    }

    @Test void unavailableOnlineStoreRemainsServiceUnavailable() {
        var down = new DataAccessResourceFailureException("fixture down");
        when(sessions.getBySid(SID)).thenThrow(down);
        assertSame(down, assertThrows(DataAccessResourceFailureException.class, () -> verifier.verify(proof(token))));
    }

    @Test void internalProofNeverPrintsToken() { assertFalse(proof(token).toString().contains(token)); }

    private TenantSessionProof proof(String value) {
        return new TenantSessionProof(value, SID, 1L, "42", CLIENT, Instant.now().plusSeconds(300));
    }
    private OAuth2Authorization authorization(String value) {
        return OAuth2Authorization.withRegisteredClient(client).id(SID).principalName("alice")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).authorizedScopes(Set.of("system"))
                .accessToken(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, value,
                        Instant.now().minusSeconds(1), Instant.now().plusSeconds(600), Set.of("system"))).build();
    }
    private String sign(String issuer, String audience, String tenant, Instant nbf, Instant expires) {
        var claims = JwtClaimsSet.builder().issuer(issuer).subject("alice").audience(List.of(audience))
                .issuedAt(expires.minusSeconds(1200)).notBefore(nbf).expiresAt(expires)
                .claim(InJwtClaimNames.SID, SID).claim(InJwtClaimNames.ID, 1L).claim(InJwtClaimNames.TENANT, Long.valueOf(tenant)).build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims)).getTokenValue();
    }
}
