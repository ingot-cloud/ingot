package com.ingot.framework.security.oauth2.jwt;

import java.time.Instant;
import java.util.Optional;

import com.ingot.framework.core.context.RequestContextHolder;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import com.ingot.framework.security.oauth2.server.authorization.SessionTokenAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * <p>将租户校验取得的在线身份一次性交给同次资源认证的用户转换器。
 * 仅绑定当前 Servlet 请求、当前线程、权威实例和同一个已验签 JWT 对象。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class ValidatedSession {
    private static final String KEY = ValidatedSession.class.getName();

    private final Thread thread = Thread.currentThread();
    private final SessionTokenAuthority authority;
    private final Jwt jwt;
    private final OnlineToken session;

    private ValidatedSession(SessionTokenAuthority authority, Jwt jwt, OnlineToken session) {
        this.authority = authority;
        this.jwt = jwt;
        this.session = session;
    }

    static void clear() {
        RequestContextHolder.getRequest().ifPresent(request -> request.removeAttribute(KEY));
    }

    static void bind(SessionTokenAuthority authority, Jwt jwt, OnlineToken session) {
        RequestContextHolder.getRequest().ifPresent(request ->
                request.setAttribute(KEY, new ValidatedSession(authority, jwt, session)));
    }

    /**
     * 消费本次校验结果，缺少或不匹配时仍由权威服务核对实际 AT 和 sid。
     *
     * @param authority 当前认证的权威服务
     * @param jwt 当前已验签令牌
     * @param sid 令牌中的会话标识
     * @return 当前有效身份，明确失效时为空
     */
    public static Optional<OnlineToken> consume(SessionTokenAuthority authority, Jwt jwt, String sid) {
        var request = RequestContextHolder.getRequest().orElse(null);
        if (request != null) {
            Object value = request.getAttribute(KEY);
            request.removeAttribute(KEY);
            if (value instanceof ValidatedSession result && result.thread == Thread.currentThread()
                    && result.authority == authority && result.jwt == jwt && sid.equals(result.session.getSid())) {
                Instant expiry = result.session.getExpiresAt();
                if (expiry != null && expiry.isAfter(Instant.now())) {
                    return Optional.of(result.session);
                }
            }
        }
        return authority.resolveAccessToken(jwt.getTokenValue(), sid);
    }
}
