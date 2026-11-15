package com.ingot.cloud.auth.client;

import java.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;

import com.ingot.framework.commons.constants.RedisKeyConstants;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.data.redis.config.InRedisTemplateConfiguration;
import com.ingot.framework.security.core.InSecurityProperties;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.OnlineSessionRegistration;
import com.ingot.framework.security.oauth2.server.authorization.RedisOAuth2AuthorizationService;
import com.ingot.framework.security.oauth2.server.authorization.RedisOnlineTokenService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationCode;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>真实 Redis 验证授权主体、部门只读视图、令牌索引、会话续期、TTL 和时间编码隔离。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named = "TIME_TEST_REDIS_HOST", matches = ".+")
class RedisAuthorizationTimeContractTest {
    @Test
    void authorizationAndSessionInstantsSurviveRoundTripRefreshAndRevocation() {
        var config = new RedisStandaloneConfiguration(System.getenv("TIME_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv().getOrDefault("TIME_TEST_REDIS_PORT", "6379")));
        String password = System.getenv("TIME_TEST_REDIS_PASSWORD");
        if (password != null && !password.isEmpty()) config.setPassword(password);
        var factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        factory.start();
        var template = new InRedisTemplateConfiguration().redisTemplate(factory);
        TimeZone original = TimeZone.getDefault();
        try {
            for (String zone : new String[]{"UTC", "Asia/Shanghai", "America/New_York"}) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                String prefix = "time-contract-" + UUID.randomUUID();
                var client = RegisteredClient.withId(prefix).clientId(prefix)
                        .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                        .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                        .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                        .redirectUri("https://example.test/callback").scope("probe").build();
                var sessions = new RedisOnlineTokenService(template, new InSecurityProperties());
                var authorizations = new RedisOAuth2AuthorizationService(template, sessions,
                        new InMemoryRegisteredClientRepository(client));
                Instant issued = Instant.now();
                Instant accessUntil = issued.plusSeconds(120);
                Instant sessionUntil = issued.plusSeconds(600);
                var code = new OAuth2AuthorizationCode(prefix + "-code", issued, issued.plusSeconds(60));
                var access = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, prefix + "-access",
                        issued, accessUntil, Set.of("probe"));
                var refresh = new OAuth2RefreshToken(prefix + "-refresh", issued, sessionUntil);
                var identity = new AuthorizationContext(AuthorizationDomain.TENANT, "987654321", "987654321", "987654322");
                var departments = List.of(987654323L, 987654324L);
                var user = InUser.stateless(987654321L, 987654321L, prefix, "standard", "0", prefix,
                        List.of(), departments, Map.of()).toBuilder().authorizationContext(identity)
                        .meta(Map.of("deadline", sessionUntil.toEpochMilli())).build();
                var principal = UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
                var authorization = OAuth2Authorization.withRegisteredClient(client).id(prefix)
                        .principalName(prefix).authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                        .authorizedScopes(Set.of("probe")).attribute("deadline", sessionUntil.toEpochMilli())
                        .attribute("state", prefix + "-state")
                        .attribute(Principal.class.getName(), principal)
                        .token(code).token(access).token(refresh).build();
                try {
                    authorizations.save(authorization);
                    sessions.save(user, new OnlineSessionRegistration(prefix, prefix + "-jti", accessUntil, sessionUntil));
                    var loaded = authorizations.findByToken(code.getTokenValue(), new OAuth2TokenType("code"));
                    assertNotNull(loaded);
                    assertEquals(code.getIssuedAt(), loaded.getToken(OAuth2AuthorizationCode.class).getToken().getIssuedAt());
                    assertEquals(sessionUntil, loaded.getRefreshToken().getToken().getExpiresAt());
                    assertEquals(prefix, authorizations.findByToken(access.getTokenValue(), OAuth2TokenType.ACCESS_TOKEN).getId());
                    assertEquals(prefix, authorizations.findByToken(refresh.getTokenValue(), OAuth2TokenType.REFRESH_TOKEN).getId());
                    assertEquals(prefix, authorizations.findByToken(prefix + "-state", new OAuth2TokenType("state")).getId());
                    assertEquals(prefix, authorizations.findByToken(prefix + "-state", null).getId());
                    assertNull(authorizations.findByToken(refresh.getTokenValue(), OAuth2TokenType.ACCESS_TOKEN));
                    assertNull(authorizations.findByToken(access.getTokenValue(), OAuth2TokenType.REFRESH_TOKEN));
                    var online = sessions.getBySid(prefix).orElseThrow();
                    assertEquals(sessionUntil, online.getExpiresAt());
                    assertEquals(identity, online.getAuthorizationContext());
                    assertEquals(departments, online.getDeptIds());
                    Authentication restoredPrincipal = loaded.getAttribute(Principal.class.getName());
                    assertNotNull(restoredPrincipal);
                    var restoredUser = assertInstanceOf(InUser.class, restoredPrincipal.getPrincipal());
                    assertEquals(identity, restoredUser.getAuthorizationContext());
                    assertEquals(departments, restoredUser.getDeptIds());
                    assertThrows(UnsupportedOperationException.class, () -> restoredUser.getDeptIds().add(987654325L));
                    assertEquals(sessionUntil.toEpochMilli(), (Long) loaded.getAttribute("deadline"));
                    Instant firstIssuedAt = online.getIssuedAt();
                    Long ttl = template.getExpire(RedisKeyConstants.OnlineToken.sidKey(prefix));
                    assertNotNull(ttl);
                    assertTrue(ttl > 120 && ttl <= 600);

                    var renewedAccess = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, prefix + "-renewed-access",
                            issued.plusSeconds(1), issued.plusSeconds(121), Set.of("probe"));
                    var renewedRefresh = new OAuth2RefreshToken(prefix + "-renewed-refresh", issued.plusSeconds(1), sessionUntil);
                    authorization = OAuth2Authorization.from(loaded).token(renewedAccess).token(renewedRefresh).build();
                    authorizations.save(authorization);
                    sessions.save(user, new OnlineSessionRegistration(prefix, prefix + "-renewed-jti",
                            renewedAccess.getExpiresAt(), sessionUntil));
                    var renewed = sessions.getBySid(prefix).orElseThrow();
                    assertEquals(prefix, renewed.getSid());
                    assertEquals(prefix + "-renewed-jti", renewed.getJti());
                    assertEquals(firstIssuedAt, renewed.getIssuedAt());
                    assertEquals(sessionUntil, renewed.getExpiresAt());
                    assertEquals(identity, renewed.getAuthorizationContext());
                    assertEquals(departments, renewed.getDeptIds());
                    Authentication renewedPrincipal = authorizations.findById(prefix).getAttribute(Principal.class.getName());
                    var renewedUser = assertInstanceOf(InUser.class, renewedPrincipal.getPrincipal());
                    assertEquals(identity, renewedUser.getAuthorizationContext());
                    assertEquals(departments, renewedUser.getDeptIds());
                    assertThrows(UnsupportedOperationException.class, () -> renewedUser.getDeptIds().clear());
                    assertEquals(prefix, authorizations.findByToken(renewedAccess.getTokenValue(), OAuth2TokenType.ACCESS_TOKEN).getId());
                    assertEquals(prefix, authorizations.findByToken(renewedRefresh.getTokenValue(), OAuth2TokenType.REFRESH_TOKEN).getId());
                    assertNull(authorizations.findByToken(refresh.getTokenValue(), OAuth2TokenType.REFRESH_TOKEN));
                    assertNull(authorizations.findByToken(refresh.getTokenValue(), null));
                    assertNull(authorizations.findByToken(access.getTokenValue(), OAuth2TokenType.ACCESS_TOKEN));
                    assertNull(authorizations.findByToken(access.getTokenValue(), null));
                    authorizations.remove(authorization);
                    assertNull(authorizations.findById(prefix));
                    assertNull(authorizations.findByToken(refresh.getTokenValue(), OAuth2TokenType.REFRESH_TOKEN));
                    assertNull(authorizations.findByToken(renewedAccess.getTokenValue(), OAuth2TokenType.ACCESS_TOKEN));
                    assertTrue(sessions.getBySid(prefix).isEmpty());
                    assertTrue(sessions.listSids(987654321L, prefix, 987654321L).isEmpty());
                } finally {
                    authorizations.remove(authorization);
                    // 所有键都带独立随机前缀；清理刷新前旧索引以及异常路径残留。
                    String onlineKey = RedisKeyConstants.OnlineToken.onlineUserKey(987654321L, prefix);
                    template.opsForSet().remove(RedisKeyConstants.OnlineToken.ONLINE_REGISTRY, onlineKey);
                    template.delete(List.of(RedisKeyConstants.OnlineToken.sidKey(prefix),
                            RedisKeyConstants.OnlineToken.userSetKey(987654321L, prefix, 987654321L), onlineKey));
                    for (String token : List.of(code.getTokenValue(), access.getTokenValue(), refresh.getTokenValue(),
                            prefix + "-renewed-access", prefix + "-renewed-refresh", prefix + "-state")) {
                        template.delete("oauth2:token:" + com.ingot.framework.commons.utils.DigestUtil.sha256(token));
                    }
                }
            }
        } finally {
            TimeZone.setDefault(original);
            factory.destroy();
        }
    }
}
