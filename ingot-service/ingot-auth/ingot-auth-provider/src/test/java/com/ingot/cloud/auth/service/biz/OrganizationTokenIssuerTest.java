package com.ingot.cloud.auth.service.biz;

import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import com.ingot.cloud.auth.api.model.dto.TenantSessionProof;
import com.ingot.cloud.auth.api.model.dto.TenantSwitchIssueRequest;
import com.ingot.cloud.auth.config.OrganizationJwtDecoder;
import com.ingot.cloud.auth.config.OrganizationTokenConfiguration;
import com.ingot.cloud.iam.api.model.dto.user.OrganizationIdentity;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.security.TokenAuthTypeEnum;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.jwt.JwtClaimNamesExtension;
import com.ingot.framework.security.oauth2.server.authorization.OnlineSessionRegistration;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import com.ingot.framework.security.oauth2.server.authorization.OnlineTokenService;
import com.ingot.framework.security.oauth2.server.authorization.authentication.AuthenticatedMemberBinder;
import com.ingot.framework.security.oauth2.server.authorization.session.SessionRegistrar;
import com.ingot.framework.security.oauth2.server.authorization.token.AbsoluteTokenExpiry;
import com.ingot.framework.security.oauth2.server.authorization.token.JwtOAuth2TokenCustomizer;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.authorization.InMemoryOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.security.oauth2.server.authorization.token.DefaultOAuth2TokenContext;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * <p>真实 RSA 签发与 refresh 生成器组合验证：目标成员独立、原登录绝对截止保留。</p>
 * @author jy
 * @since 1.0.0
 */
class OrganizationTokenIssuerTest {
    @Test
    void issuesNewMemberAndRefreshCannotExtendOriginalDeadline() throws Exception {
        var key = new RSAKeyGenerator(2048).keyID("organization-issuer-fixture").generate();
        var keys = new ImmutableJWKSet<com.nimbusds.jose.proc.SecurityContext>(new JWKSet(key));
        var settings = AuthorizationServerSettings.builder().issuer("https://auth.example.test").build();
        var decoder = new OrganizationJwtDecoder(keys, settings);
        var registrar = mock(SessionRegistrar.class);
        var binder = mock(AuthenticatedMemberBinder.class);
        var generator = new OrganizationTokenConfiguration().organizationTokenGenerator(new NimbusJwtEncoder(keys),
                new JwtOAuth2TokenCustomizer(registrar, binder));
        var client = RegisteredClient.withId("tenant-client").clientId("in-bff-tenant")
                .clientSecret("fixture-only").clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN).redirectUri("https://tenant.test/callback")
                .scope("system").tokenSettings(TokenSettings.builder().reuseRefreshTokens(false)
                        .accessTokenTimeToLive(Duration.ofHours(1)).refreshTokenTimeToLive(Duration.ofDays(1)).build()).build();
        var authorizations = new InMemoryOAuth2AuthorizationService();
        var sessions = mock(OnlineTokenService.class);
        var deadline = Instant.ofEpochSecond(Instant.now().plusSeconds(300).getEpochSecond());
        var source = OnlineToken.builder().sid("source-session").userId(1L).tenantId(42L)
                .clientId(client.getClientId()).authType(TokenAuthTypeEnum.STANDARD.getValue())
                .userType(UserTypeEnum.ADMIN.getValue()).expiresAt(deadline).build();
        authorizations.save(OAuth2Authorization.withRegisteredClient(client).id(source.getSid()).principalName("alice")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).authorizedScopes(Set.of("system"))
                .accessToken(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "source-access",
                        Instant.now().minusSeconds(1), deadline, Set.of("system")))
                .refreshToken(new OAuth2RefreshToken("source-refresh", Instant.now().minusSeconds(1), deadline)).build());
        doAnswer(invocation -> {
            InUser user = invocation.getArgument(0);
            OnlineSessionRegistration registration = invocation.getArgument(1);
            when(sessions.getBySid(registration.sid())).thenReturn(Optional.of(OnlineToken.builder()
                    .sid(registration.sid()).userId(user.getId()).tenantId(user.getTenantId())
                    .clientId(user.getClientId()).authorizationContext(user.getAuthorizationContext())
                    .expiresAt(registration.sessionExpiresAt()).build()));
            return null;
        }).when(registrar).register(any(), any());
        var target = new OrganizationIdentity(new AuthorizationContext(AuthorizationDomain.TENANT, "43", "1", "4301"),
                "alice", List.of(431L));
        var request = new TenantSwitchIssueRequest(new TenantSessionProof("source-access", source.getSid(), 1L, "42",
                client.getClientId(), deadline), "43", "result-session");
        var result = new OrganizationTokenIssuer(new InMemoryRegisteredClientRepository(client), generator,
                authorizations, sessions, settings).issue(request, source, target, deadline);
        assertEquals("result-session", result.sid());
        assertEquals(deadline, result.expiresAt());
        var jwt = decoder.decode(result.accessToken());
        assertEquals(result.sid(), JwtClaimNamesExtension.getSid(jwt));
        assertEquals(43L, JwtClaimNamesExtension.getTenantId(jwt));
        assertFalse(jwt.getExpiresAt().isAfter(deadline));
        var saved = authorizations.findById(result.sid());
        assertNotNull(saved);
        assertEquals(deadline, AbsoluteTokenExpiry.deadline(saved));
        Authentication principal = saved.getAttribute(Principal.class.getName());
        var user = (InUser) principal.getPrincipal();
        assertEquals(target.context(), user.getAuthorizationContext());
        assertEquals(List.of(431L), user.getDeptIds());
        assertTrue(user.getAuthorities().isEmpty());
        assertFalse(saved.getRefreshToken().getToken().getExpiresAt().isAfter(deadline));
        var serverContext = mock(AuthorizationServerContext.class);
        when(serverContext.getIssuer()).thenReturn(settings.getIssuer());
        when(serverContext.getAuthorizationServerSettings()).thenReturn(settings);
        var refreshContext = DefaultOAuth2TokenContext.builder().registeredClient(client).principal(principal)
                .authorizationServerContext(serverContext)
                .authorization(saved).authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                .authorizedScopes(client.getScopes());
        var nextAccess = (Jwt) generator.generate(refreshContext.tokenType(OAuth2TokenType.ACCESS_TOKEN).build());
        var nextRefresh = (OAuth2RefreshToken) generator.generate(refreshContext.tokenType(OAuth2TokenType.REFRESH_TOKEN).build());
        assertNotNull(nextAccess);
        assertNotNull(nextRefresh);
        assertFalse(nextAccess.getExpiresAt().isAfter(deadline));
        assertFalse(nextRefresh.getExpiresAt().isAfter(deadline));
        verifyNoInteractions(binder);
    }
}
