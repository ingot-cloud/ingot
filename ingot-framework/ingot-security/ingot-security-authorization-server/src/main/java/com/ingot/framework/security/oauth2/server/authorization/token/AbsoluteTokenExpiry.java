package com.ingot.framework.security.oauth2.server.authorization.token;

import java.time.Instant;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;

/**
 * <p>在身份切换及后续 refresh 中保留原认证的绝对截止，不改变普通登录期限。</p>
 * @author jy
 * @since 1.0.0
 */
public final class AbsoluteTokenExpiry {
    /** Authorization 属性使用 epoch seconds，避免内部类型序列化歧义。 */
    public static final String ATTRIBUTE = "ingot.absoluteExpiresAt";
    private AbsoluteTokenExpiry() { }

    /** 返回本授权的认证截止；普通授权没有该属性。 */
    public static Instant deadline(OAuth2Authorization authorization) {
        Object value = authorization == null ? null : authorization.getAttribute(ATTRIBUTE);
        return value instanceof Number seconds ? Instant.ofEpochSecond(seconds.longValue()) : null;
    }

    /** 将默认 token 或在线会话期限截断到认证截止。 */
    public static Instant cap(OAuth2Authorization authorization, Instant candidate) {
        Instant deadline = deadline(authorization);
        return deadline != null && deadline.isBefore(candidate) ? deadline : candidate;
    }
}
