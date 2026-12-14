package com.ingot.cloud.gateway.config;

import java.util.Set;
import java.util.stream.Collectors;

import com.ingot.cloud.security.api.support.HoneypotEventFields;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * <p>网关启动时加载的蜜罐配置，默认不采集、不信任代理。</p>
 *
 * @author jy
 * @since 1.0.0
 * @param enabled 是否启用预留路径观察
 * @param trustedProxies 覆盖 X-Real-IP 的直连反向代理 IP 字面量
 */
@ConfigurationProperties(prefix = "ingot.security.honeypot", ignoreUnknownFields = false)
public record HoneypotProperties(boolean enabled, Set<String> trustedProxies) {

    /** 启动时拒绝域名、通配符和无效代理配置。 */
    public HoneypotProperties {
        trustedProxies = trustedProxies == null ? Set.of() : trustedProxies.stream().map(value -> {
            String ip = HoneypotEventFields.ip(value);
            if (ip == null) {
                throw new IllegalArgumentException("蜜罐可信代理必须是 IP 地址");
            }
            return ip;
        }).collect(Collectors.toUnmodifiableSet());
    }
}
