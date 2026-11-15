package com.ingot.cloud.auth.ledger;

import java.util.Map;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * <p>每服务独立签名密钥和能力，生产通过外部秘密配置注入。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter @Setter
@ToString(onlyExplicitlyIncluded = true)
@ConfigurationProperties("ingot.security.session-authority")
public class AuthorityServiceProperties {
    /** 允许的调用者密钥版本映射，可并存轮换。 */
    private Map<String, Caller> callers = Map.of();
    /**
     * <p>内部调用者凭据，禁止进入日志。</p>
     * @param secret 独立Base64 HMAC密钥
     * @param role 最小调用能力
     * @author jy
     * @since 1.0.0
     */
    public record Caller(String secret, AuthorityServiceRole role) {
        /** 不输出服务密钥。 */
        @Override public String toString() { return "AuthorityCaller[redacted]"; }
    }
}
