package com.ingot.framework.security.oauth2.jwt;

import com.ingot.framework.commons.utils.SecretPolicy;
import java.util.ArrayList;
import java.util.List;

import com.ingot.framework.security.core.InSecurityProperties;
import com.ingot.framework.security.oauth2.server.authorization.OnlineTokenService;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;

/**
 * <p>Description  : 自定义JwtValidators.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2021/10/8.</p>
 * <p>Time         : 1:51 下午.</p>
 */
public final class CustomJwtValidators {
    /** 公钥缓存命中后仍按 JWT 真实头核对用途和吊销状态。 */
    public static OAuth2TokenValidatorResult validateKey(Jwt jwt) {
        var headers = jwt.getHeaders();
        if ("RS256".equals(headers.get("alg")) && headers.get("kid") instanceof String id
                && SecretPolicy.allows(SecretPolicy.JWT, id))
            return OAuth2TokenValidatorResult.success();
        return OAuth2TokenValidatorResult.failure(
                new OAuth2Error("invalid_token"));
    }

    private CustomJwtValidators() {
    }

    /**
     * <p>
     * Create a {@link Jwt} Validator that contains all standard validators when an issuer
     * is known.
     * </p>
     * <p>
     * User's wanting to leverage the defaults plus additional validation can add the
     * result of this method to {@code DelegatingOAuth2TokenValidator} along with the
     * additional validators.
     * </p>
     *
     * @param issuer the issuer
     * @return - a delegating validator containing all standard validators as well as any
     * supplied
     */
    public static OAuth2TokenValidator<Jwt> createDefaultWithIssuer(String issuer,
                                                                    InSecurityProperties properties,
                                                                    OnlineTokenService onlineTokenService) {
        List<OAuth2TokenValidator<Jwt>> validators = new ArrayList<>();
        validators.add(CustomJwtValidators::validateKey);
        validators.add(new JwtTimestampValidator());
        validators.add(new JwtIssuerValidator(issuer));
        validators.add(new JwtTenantValidator(properties, onlineTokenService));
        return new DelegatingOAuth2TokenValidator<>(validators);
    }

    /**
     * 创建一个{@link Jwt}验证器，包含所有标准验证器。
     *
     * @param properties {@link InSecurityProperties}
     * @return {@link OAuth2TokenValidator}
     */
    public static OAuth2TokenValidator<Jwt> createDefault(InSecurityProperties properties,
                                                          OnlineTokenService onlineTokenService) {
        List<OAuth2TokenValidator<Jwt>> validators = new ArrayList<>();
        validators.add(CustomJwtValidators::validateKey);
        validators.add(new JwtTimestampValidator());
        validators.add(new JwtTenantValidator(properties, onlineTokenService));
        return new DelegatingOAuth2TokenValidator<>(validators);
    }
}
