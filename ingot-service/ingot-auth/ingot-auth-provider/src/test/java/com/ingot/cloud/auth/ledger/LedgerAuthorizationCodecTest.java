package com.ingot.cloud.auth.ledger;

import java.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>账本沿用安全 OAuth 编码，部门只读、凭据及协议时间不能因存储迁移变化。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerAuthorizationCodecTest {
    @Test
    void credentialPrincipalAndReadonlyDepartmentInstantsRoundTrip() {
        var client = RegisteredClient.withId("registered").clientId("client")
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN).build();
        var codec = new LedgerAuthorizationCodec(new InMemoryRegisteredClientRepository(client));
        Instant now = Instant.parse("2026-11-13T01:02:03.123456Z");
        var identity = new AuthorizationContext(AuthorizationDomain.TENANT, "2", "1", "3");
        var user = InUser.stateless(1L, 2L, "client", "1", "0", "account", List.of(), List.of(4L, 5L), Map.of())
                .toBuilder().authorizationContext(identity).build();
        var principal = UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
        var authorization = OAuth2Authorization.withRegisteredClient(client).id("sid").principalName("account")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).authorizedScopes(Set.of("system"))
                .attribute(Principal.class.getName(), principal).attribute("ingot.absoluteExpiresAt", now.plusSeconds(120).getEpochSecond())
                .token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "access", now, now.plusSeconds(30), Set.of("system")))
                .refreshToken(new OAuth2RefreshToken("refresh", now, now.plusSeconds(120))).build();
        var online = OnlineToken.builder().sid("sid").userId(1L).tenantId(2L).clientId("client")
                .authorizationContext(identity).deptIds(List.of(4L, 5L)).issuedAt(now).expiresAt(now.plusSeconds(120)).build();
        TimeZone original = TimeZone.getDefault();
        try {
            for (String zone : new String[]{"UTC", "Asia/Shanghai", "America/New_York"}) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                var saved = codec.decode(codec.encode(authorization, online));
                assertEquals(now.plusSeconds(120), saved.authorization().getRefreshToken().getToken().getExpiresAt());
                assertEquals(now, saved.online().getIssuedAt());
                assertEquals(identity, saved.online().getAuthorizationContext());
                assertEquals(List.of(4L, 5L), saved.online().getDeptIds());
                UsernamePasswordAuthenticationToken restored = saved.authorization().getAttribute(Principal.class.getName());
                InUser loaded = assertInstanceOf(InUser.class, restored.getPrincipal());
                assertEquals(identity, loaded.getAuthorizationContext());
                assertThrows(UnsupportedOperationException.class, () -> loaded.getDeptIds().add(6L));
                assertFalse(saved.toString().contains("access"));
            }
        } finally { TimeZone.setDefault(original); }
        String unknownSchema = codec.encode(authorization, online).replace("\"schemaVersion\":1", "\"schemaVersion\":2");
        assertThrows(IllegalStateException.class, () -> codec.decode(unknownSchema));
    }
}
