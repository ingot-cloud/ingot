package com.ingot.cloud.auth.config;

import com.ingot.framework.commons.utils.SecretPolicy;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.stereotype.Component;

/**
 * <p>切换专用的验签器；在线状态由严格验证器另读，避免通用 JWT 宽限混淆存储故障。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
public class OrganizationJwtDecoder {
    private final JwtDecoder decoder;

    /** 必须显式初始化 Nimbus 验签器，不能复用带在线态降级策略的通用 decoder。 */
    public OrganizationJwtDecoder(JWKSource<SecurityContext> keys, AuthorizationServerSettings settings) {
        var processor = new DefaultJWTProcessor<SecurityContext>();
        processor.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, keys));
        processor.setJWTClaimsSetVerifier((claims, context) -> { });
        var nimbus = new NimbusJwtDecoder(processor);
        nimbus.setJwtValidator(JwtValidators.createDefaultWithIssuer(settings.getIssuer()));
        decoder = nimbus;
    }

    /** 验签并验证标准 JWT 时间与 issuer，失败不输出原 token。 */
    public Jwt decode(String token) {
        Jwt jwt = decoder.decode(token);
        if (!SecretPolicy.allows(SecretPolicy.JWT, jwt.getHeaders().get("kid") instanceof String id ? id : null))
            throw new BadJwtException("Signing key unavailable");
        return jwt;
    }
}
