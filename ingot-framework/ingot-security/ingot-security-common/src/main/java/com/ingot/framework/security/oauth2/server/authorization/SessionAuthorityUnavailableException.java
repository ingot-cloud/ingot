package com.ingot.framework.security.oauth2.server.authorization;

import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.server.resource.BearerTokenError;

/**
 * <p>依赖故障不能伪装成注销，也不允许JWT-only宽限。</p>
 * @author jy
 * @since 1.0.0
 */
public final class SessionAuthorityUnavailableException extends OAuth2AuthenticationException {
    /** 稳定503错误，不携带底层SQL、地址或凭据。 */
    public SessionAuthorityUnavailableException() {
        super(new BearerTokenError("temporarily_unavailable", HttpStatus.SERVICE_UNAVAILABLE, "Session authority is unavailable", null));
    }
}
