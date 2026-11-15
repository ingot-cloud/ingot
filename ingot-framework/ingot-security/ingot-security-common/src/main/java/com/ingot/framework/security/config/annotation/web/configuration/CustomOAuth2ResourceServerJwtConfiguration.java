package com.ingot.framework.security.config.annotation.web.configuration;

import java.util.HashSet;
import java.util.Set;

import com.ingot.framework.security.core.InSecurityProperties;
import com.ingot.framework.security.oauth2.jwt.CustomJwtValidators;
import com.ingot.framework.security.oauth2.jwt.JwkSupplier;
import com.ingot.framework.security.oauth2.jwt.ResourceServerJwkSupplier;
import com.ingot.framework.security.oauth2.server.authorization.OnlineTokenService;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.JWSKeySelector;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.proc.ConfigurableJWTProcessor;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.security.oauth2.resource.ConditionalOnIssuerLocationJwtDecoder;
import org.springframework.boot.autoconfigure.security.oauth2.resource.OAuth2ResourceServerProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoders;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/**
 * <p>Description  : 自定义资源服务器Jwt配置.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2021/10/8.</p>
 * <p>Time         : 11:09 上午.</p>
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class CustomOAuth2ResourceServerJwtConfiguration {

    /**
     * 参考 {@link org.springframework.boot.autoconfigure.security.oauth2.resource.servlet.OAuth2ResourceServerJwtConfiguration}
     */
    @Bean
    @ConditionalOnMissingBean(JwtDecoder.class)
    @ConditionalOnIssuerLocationJwtDecoder
    JwtDecoder jwtDecoderByIssuerUri(OAuth2ResourceServerProperties properties,
                                     InSecurityProperties inSecurityProperties,
                                     OnlineTokenService onlineTokenService) {
        log.info("[CustomOAuth2ResourceServerJwtConfiguration] jwtDecoderByIssuerUri, 使用CustomJwtValidators.createDefaultWithIssuer");
        OAuth2ResourceServerProperties.Jwt jwt = properties.getJwt();
        NimbusJwtDecoder jwtDecoder = JwtDecoders.fromIssuerLocation(jwt.getIssuerUri());
        // 扩展 JwtValidator
        jwtDecoder.setJwtValidator(CustomJwtValidators.createDefaultWithIssuer(
                jwt.getIssuerUri(), inSecurityProperties, onlineTokenService));
        return jwtDecoder;
    }

    /** Auth使用本地持久公钥，其余服务从Auth公开JWK端点获得验签公钥。 */
    @Bean
    @ConditionalOnMissingBean(JwtDecoder.class)
    JwtDecoder jwtDecoder(InSecurityProperties properties,
            org.springframework.beans.factory.ObjectProvider<JWKSource<SecurityContext>> localKeys,
            com.ingot.framework.commons.model.bff.SessionAuthorityClientProperties authority,
            OnlineTokenService onlineTokenService) {
        NimbusJwtDecoder decoder;
        var source = localKeys.getIfAvailable();
        if (source != null) {
            var processor = new DefaultJWTProcessor<SecurityContext>();
            processor.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.Family.RSA, source));
            processor.setJWTClaimsSetVerifier((claims, context) -> { });
            decoder = new NimbusJwtDecoder(processor);
        } else {
            authority.validate();
            decoder = NimbusJwtDecoder.withJwkSetUri(authority.getBaseUrl().resolve("/oauth2/jwks").toString()).build();
        }
        decoder.setJwtValidator(CustomJwtValidators.createDefault(properties, onlineTokenService));
        return decoder;
    }
}
