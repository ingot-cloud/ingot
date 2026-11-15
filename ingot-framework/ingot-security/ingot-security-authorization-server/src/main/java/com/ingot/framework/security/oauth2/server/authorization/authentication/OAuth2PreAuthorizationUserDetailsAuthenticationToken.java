package com.ingot.framework.security.oauth2.server.authorization.authentication;

/**
 * <p>标记预授权端点在签发授权码前执行的账号凭证校验，区别于直接 token grant。</p>
 *
 * <p>仅由预授权专用 converter 创建；保留 password/social 凭证方式供账号查询和校验，
 * 客户端准入要求已登记 pre_authorization_code，不据此开放直接 password/social grant。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class OAuth2PreAuthorizationUserDetailsAuthenticationToken extends OAuth2UserDetailsAuthenticationToken {
    /** 将服务端已解析的凭证请求限定为预授权校验，不能从客户端参数建立此标记。 */
    public OAuth2PreAuthorizationUserDetailsAuthenticationToken(OAuth2UserDetailsAuthenticationToken request) {
        super(request.getPrincipal(), request.getCredentials(), request.getGrantType(), request.getClient());
    }
}
