package com.ingot.framework.security.oauth2.server.resource.authentication;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import cn.hutool.core.util.StrUtil;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.jwt.JwtClaimNamesExtension;
import com.ingot.framework.security.oauth2.jwt.ValidatedSession;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import com.ingot.framework.security.oauth2.server.authorization.OnlineTokenService;
import com.ingot.framework.security.oauth2.server.authorization.SessionStoreAvailability;
import com.ingot.framework.security.oauth2.server.authorization.SessionTokenAuthority;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.convert.converter.Converter;
import org.springframework.dao.DataAccessException;
import org.springframework.lang.NonNull;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.StringUtils;

/**
 * <p>把校验通过的 JWT 还原成 {@link InUser}：定位性声明取自 JWT，权限与身份属性取自在线会话。</p>
 *
 * <p>用户转换仅接收同一次租户校验取得的在线身份，或直接查询权威服务。
 * 会话缺失不能仅凭 JWT 声明建立登录态。</p>
 *
 * @author wangchao
 * @since 1.0.0
 * @see OnlineTokenService
 */
@Slf4j
@RequiredArgsConstructor
public class JwtInUserConverter implements Converter<Jwt, InUser> {
    private static final String DEFAULT_AUTHORITIES_CLAIM_DELIMITER = " ";

    private final OnlineTokenService onlineTokenService;
    private final SessionStoreAvailability sessionStoreAvailability;

    @Override
    public InUser convert(@NonNull Jwt source) {
        String sid = JwtClaimNamesExtension.getSid(source);
        if (StrUtil.isEmpty(sid)) {
            log.error("[JwtInUserConverter] JWT 缺少 sid 声明，拒绝该 Token");
            throw invalidToken("The sid claim is missing.");
        }

        OnlineToken session = readSession(source, sid);
        Long id = JwtClaimNamesExtension.getId(source);
        Long tenantId = JwtClaimNamesExtension.getTenantId(source);
        String clientId = JwtClaimNamesExtension.getAud(source);
        String username = JwtClaimNamesExtension.getUsername(source);

        if ((session.getAuthorizationContext() != null || onlineTokenService instanceof SessionTokenAuthority)
                && (!Objects.equals(id, session.getUserId())
                    || !Objects.equals(tenantId, session.getTenantId())
                    || !Objects.equals(clientId, session.getClientId()))) {
            throw invalidToken("The session identity does not match the token.");
        }

        log.debug("[JwtInUserConverter] authoritative identity resolved");

        try {
            var verified = new java.util.HashMap<String, Object>();
            if (session.getExpiresAt() != null) verified.put("onlineSessionUntil", session.getExpiresAt());
            if (session.getSessionBinding() != null) verified.put("sessionBinding", session.getSessionBinding());
            return InUser.stateless(
                    id,
                    tenantId,
                    clientId,
                    session.getAuthType(),
                    session.getUserType(),
                    username,
                    mergeAuthorities(source, session),
                    session.getDeptIds(),
                    java.util.Map.of()
            ).toBuilder().authorizationContext(session.getAuthorizationContext())
                    .meta(java.util.Map.copyOf(verified)).build();
        } catch (IllegalArgumentException exception) {
            throw invalidToken("The session identity does not match the token.");
        }
    }

    /** 实际AT和sid必须得到权威确认；不存在拒绝，依赖故障返回503。 */
    private OnlineToken readSession(Jwt jwt, String sid) {
        try {
            OnlineToken session = onlineTokenService instanceof SessionTokenAuthority authority
                    ? ValidatedSession.consume(authority, jwt, sid).orElse(null) : onlineTokenService.getBySid(sid).orElse(null);
            if (session == null) throw invalidToken("The session is no longer active.");
            return session;
        } catch (DataAccessException unavailable) {
            throw new com.ingot.framework.security.oauth2.server.authorization.SessionAuthorityUnavailableException();
        }
    }

    /**
     * 合并 JWT 中的 scope 与会话中的完整权限列表。
     */
    private Collection<GrantedAuthority> mergeAuthorities(Jwt jwt, OnlineToken session) {
        Collection<GrantedAuthority> jwtAuthorities = getAuthorities(jwt);
        Set<GrantedAuthority> merged = new HashSet<>(jwtAuthorities);

        Set<String> sessionAuthorities = session.getAuthorities();
        if (sessionAuthorities != null) {
            sessionAuthorities.forEach(auth ->
                    merged.add(new SimpleGrantedAuthority(InJwtAuthenticationConverter.AUTHORITY_PREFIX + auth))
            );
        }

        log.debug("[JwtInUserConverter] 权限合并结果: jwt={}, session={}, total={}",
                jwtAuthorities.size(), sessionAuthorities == null ? 0 : sessionAuthorities.size(), merged.size());
        return merged;
    }

    private OAuth2AuthenticationException invalidToken(String description) {
        return new OAuth2AuthenticationException(
                new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN, description, null));
    }

    private Collection<GrantedAuthority> getAuthorities(Jwt jwt) {
        return getInnerAuthorities(jwt).stream()
                .map(authority -> new SimpleGrantedAuthority(
                        InJwtAuthenticationConverter.AUTHORITY_PREFIX + authority))
                .collect(Collectors.toList());
    }

    private Collection<String> getInnerAuthorities(Jwt jwt) {
        Object authorities = jwt.getClaim(JwtClaimNamesExtension.SCOPE);
        if (authorities instanceof String scope) {
            return StringUtils.hasText(scope)
                    ? Arrays.asList(scope.split(DEFAULT_AUTHORITIES_CLAIM_DELIMITER)) : Collections.emptyList();
        }
        if (authorities instanceof Collection) {
            return castAuthoritiesToCollection(authorities);
        }
        return Collections.emptyList();
    }

    @SuppressWarnings("unchecked")
    private Collection<String> castAuthoritiesToCollection(Object authorities) {
        return (Collection<String>) authorities;
    }
}
