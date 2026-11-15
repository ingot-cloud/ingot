package com.ingot.framework.security.oauth2.server.authorization.token;

import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.authentication.*;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.token.DefaultOAuth2TokenContext;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证 refresh 换发仍受原认证绝对截止限制，不向普通授权引入新期限。</p>
 * @author jy
 * @since 1.0.0
 */
class AbsoluteExpiryRefreshTokenGeneratorTest {
    @Test void refreshIsCappedToOriginalAuthenticationDeadline() {
        var client = RegisteredClient.withId("c").clientId("client").clientSecret("secret")
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN).redirectUri("https://test/cb").scope("system").build();
        var principal = new OAuth2ClientAuthenticationToken(client, ClientAuthenticationMethod.CLIENT_SECRET_BASIC, null);
        Instant deadline = Instant.now().plusSeconds(30);
        var authorization = OAuth2Authorization.withRegisteredClient(client).id("sid").principalName("alice")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .attribute(AbsoluteTokenExpiry.ATTRIBUTE, deadline.getEpochSecond()).build();
        var grant = new OAuth2RefreshTokenAuthenticationToken("refresh", principal, Set.of("system"), java.util.Map.of());
        var context = DefaultOAuth2TokenContext.builder().registeredClient(client).principal(principal)
                .authorization(authorization).authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                .authorizationGrant(grant).tokenType(OAuth2TokenType.REFRESH_TOKEN).build();
        var result = new AbsoluteExpiryRefreshTokenGenerator().generate(context);
        assertNotNull(result);
        assertEquals(Instant.ofEpochSecond(deadline.getEpochSecond()), result.getExpiresAt());
    }
}
