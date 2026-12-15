package com.ingot.cloud.auth.config;

import com.ingot.cloud.auth.ledger.LedgerSigningKeys;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;

/**
 * <p>Description  : 授权服务器 JWK 配置.</p>
 * <p>使用持久账本密钥签名，与Redis在线副本独立</p>
 * <p>Author       : jy.</p>
 * <p>Date         : 2025/12/6.</p>
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class AuthServerJwkConfiguration {

    /**
     * 授权服务器专用的账本签名器，先持久保留验签期限再执行签名
     */
    @Bean
    public JwtEncoder ledgerJwtEncoder(LedgerSigningKeys keys) {
        return parameters -> {
            if (parameters.getClaims().getExpiresAt() == null)
                throw new JwtEncodingException("A token expiry is required");
            var signing = keys.select(parameters.getClaims().getExpiresAt());
            var key = signing.key();
            var encoder = new NimbusJwtEncoder((selector, context) -> selector.select(new JWKSet(key)));
            var headers = JwsHeader.with(SignatureAlgorithm.RS256);
            if (parameters.getJwsHeader() != null) {
                if (!SignatureAlgorithm.RS256.equals(parameters.getJwsHeader().getAlgorithm()))
                    throw new JwtEncodingException("Unsupported signing algorithm");
                headers.headers(values -> values.putAll(parameters.getJwsHeader().getHeaders()));
            }
            var jwt = encoder.encode(JwtEncoderParameters.from(headers.keyId(key.getKeyID()).build(), parameters.getClaims()));
            if (!key.getKeyID().equals(jwt.getHeaders().get("kid")) || !signing.available())
                throw new JwtEncodingException("Signing key unavailable");
            return jwt;
        };
    }

    /**
     * 授权服务器专用的 JWKSource
     * 支持密钥动态刷新
     */
    @Bean
    public JWKSource<SecurityContext> authServerJwkSource(LedgerSigningKeys keys) {
        return (jwkSelector, securityContext) -> jwkSelector.select(keys.publicKeys(jwkSelector.getMatcher().getKeyIDs()));
    }
}

