package com.ingot.framework.security.oauth2.server.authorization.web.authentication;

import cn.hutool.core.util.StrUtil;
import com.ingot.framework.commons.constants.InOAuth2ParameterNames;
import com.ingot.framework.security.oauth2.core.endpoint.PreAuthorizationGrantType;
import com.ingot.framework.security.oauth2.server.authorization.authentication.OAuth2PreAuthorizationUserDetailsAuthenticationToken;
import com.ingot.framework.security.oauth2.server.authorization.authentication.OAuth2UserDetailsAuthenticationToken;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.AuthenticationConverter;

/**
 * <p>仅在预授权过滤器中解析凭证，并标记客户端应按预授权 grant 校验。</p>
 *
 * @author wangchao
 * @since 1.0.0
 */
public class OAuth2PreAuthorizationCodeRequestUserDetailsAuthenticationConverter implements AuthenticationConverter {
    private final OAuth2UserDetailsPasswordAuthenticationConverter passwordConverter = new OAuth2UserDetailsPasswordAuthenticationConverter();
    private final OAuth2UserDetailsSocialAuthenticationConverter socialConverter = new OAuth2UserDetailsSocialAuthenticationConverter();

    /** 密码或社交方式保留原凭证语义；已认证 session 预授权不重复验证凭证。 */
    @Override
    public Authentication convert(HttpServletRequest request) {
        // Must post
        if (!"POST".equals(request.getMethod())) {
            return null;
        }

        // 如果持有已经认证的OAuth2PreAuthorizationCodeRequestAuthenticationToken, 那么不进行用户认证
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (OAuth2PreAuthorizationUtils.hadOAuth2PreAuthorizationCodeRequestAuthenticationToken(authentication, request)) {
            return null;
        }

        // pre_grant_type (REQUIRED)
        String preGrantType = request.getParameter(InOAuth2ParameterNames.PRE_GRANT_TYPE);
        if (StrUtil.equals(preGrantType, PreAuthorizationGrantType.PASSWORD.value())) {
            return preAuthorization(passwordConverter.createUnauthenticated(request, authentication));
        }

        if (StrUtil.equals(preGrantType, PreAuthorizationGrantType.SOCIAL.value())) {
            return preAuthorization(socialConverter.createUnauthenticated(request, authentication));
        }

        return null;
    }

    private Authentication preAuthorization(Authentication request) {
        return new OAuth2PreAuthorizationUserDetailsAuthenticationToken((OAuth2UserDetailsAuthenticationToken) request);
    }
}
