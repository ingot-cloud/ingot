package com.ingot.framework.security.oauth2.server.authorization.token;

import java.time.Instant;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.server.authorization.token.*;

/**
 * <p>保留标准 Refresh Token 生成语义，并截断带绝对认证期限的授权。</p>
 * @author jy
 * @since 1.0.0
 */
public final class AbsoluteExpiryRefreshTokenGenerator implements OAuth2TokenGenerator<OAuth2RefreshToken> {
    private final OAuth2RefreshTokenGenerator delegate = new OAuth2RefreshTokenGenerator();

    /** 已过认证截止时不签发可延长会话的刷新令牌。 */
    @Override public OAuth2RefreshToken generate(OAuth2TokenContext context) {
        OAuth2RefreshToken token = delegate.generate(context);
        if (token == null) return null;
        Instant expiresAt = AbsoluteTokenExpiry.cap(context.getAuthorization(), token.getExpiresAt());
        if (!expiresAt.isAfter(Instant.now())) return null;
        return new OAuth2RefreshToken(token.getTokenValue(), token.getIssuedAt(), expiresAt);
    }
}
