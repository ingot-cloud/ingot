package com.ingot.framework.security.oauth2.server.authorization;

import java.net.URI;
import java.time.Duration;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * <p>IAM与Auth安全变更专用双向能力配置，与资源查询密钥隔离。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter @Setter
@ToString(onlyExplicitlyIncluded = true)
@ConfigurationProperties(SecurityMutationPeerProperties.PREFIX)
public class SecurityMutationPeerProperties {
    /** 服务认证配置前缀。 */
    public static final String PREFIX = "ingot.security.mutation-peer";
    /** 内部Auth负载均衡入口，不能带账号密码、查询或片段。 */
    private URI baseUrl;
    /** 每个消费服务独立的密钥标识。 */
    private String clientId;
    /** 外置Base64服务签名密钥，不得记录。 */
    private String clientSecret;
    /** 内部认证连接预算。 */
    private Duration connectTimeout = Duration.ofSeconds(2);
    /** 单次权威认证完整响应预算，不自动重试业务写操作。 */
    private Duration readTimeout = Duration.ofSeconds(3);
    /** 本地安全变更端口允许的独立Base64 HMAC密钥。 */
    private java.util.Map<String, String> callers = java.util.Map.of();
    /** 兼容隔离验收开关；仅测试profile可启用，仍须显式storage-mode=standalone，不能覆盖拓扑。 */
    private boolean isolatedStandaloneTest;
    /** 配置缺失属于部署错误，不能以旧缓存兜底。 */
    public void validate() {
        if (baseUrl == null || baseUrl.getHost() == null || !("http".equals(baseUrl.getScheme()) || "https".equals(baseUrl.getScheme()))
                || baseUrl.getUserInfo() != null || baseUrl.getRawQuery() != null || baseUrl.getRawFragment() != null
                || !(baseUrl.getPath().isEmpty() || "/".equals(baseUrl.getPath())) || clientId == null || clientId.isBlank()
                || clientSecret == null || connectTimeout.isNegative() || connectTimeout.isZero() || readTimeout.isNegative() || readTimeout.isZero())
            throw new IllegalArgumentException("Explicit session authority configuration is required");
        com.ingot.framework.commons.utils.SessionAuthoritySignature.sign(clientSecret, clientId, java.time.Instant.EPOCH.toString(), "POST", "/", java.util.Map.of());
    }
}
