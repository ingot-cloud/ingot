package com.ingot.cloud.auth.config;

import com.ingot.framework.security.oauth2.server.authorization.token.AbsoluteExpiryRefreshTokenGenerator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.OAuth2Token;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.server.authorization.token.*;

/**
 * <p>让内部切换与标准 refresh 共用 token 生成器，统一执行绝对认证截止。</p>
 * @author jy
 * @since 1.0.0
 */
@Configuration(proxyBeanMethods = false)
public class OrganizationTokenConfiguration {
    /** 普通登录沿用标准生成逻辑；只有带截止属性的切换授权会被截断。 */
    @Bean
    public OAuth2TokenGenerator<? extends OAuth2Token> organizationTokenGenerator(JwtEncoder encoder,
            OAuth2TokenCustomizer<JwtEncodingContext> customizer) {
        var jwt = new JwtGenerator(encoder);
        jwt.setJwtCustomizer(customizer);
        return new DelegatingOAuth2TokenGenerator(jwt, new OAuth2AccessTokenGenerator(),
                new AbsoluteExpiryRefreshTokenGenerator());
    }
}
