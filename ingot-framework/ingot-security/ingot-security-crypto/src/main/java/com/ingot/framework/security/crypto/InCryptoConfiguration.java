package com.ingot.framework.security.crypto;

import com.ingot.framework.security.crypto.hybrid.HybridCryptoService;
import com.ingot.framework.security.crypto.hybrid.HybridKeyManager;
import com.ingot.framework.security.crypto.web.DefaultSecretKeyResolver;
import com.ingot.framework.security.crypto.web.HybridPublicKeyController;
import com.ingot.framework.security.crypto.web.SecretKeyResolver;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * <p>Description  : 加密配置.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2023/9/25.</p>
 * <p>Time         : 10:25 AM.</p>
 */
@AutoConfiguration
@EnableConfigurationProperties(InCryptoProperties.class)
public class InCryptoConfiguration {

    /** 创建传统算法秘密解析器；秘密只从已绑定的进程配置读取。 */
    @Bean
    @ConditionalOnMissingBean(SecretKeyResolver.class)
    public SecretKeyResolver defaultSecretKeyResolver(InCryptoProperties properties) {
        return new DefaultSecretKeyResolver(properties);
    }

    /** 创建按 kid 管理的 HYBRID 密钥快照，不向客户端提供私钥。 */
    @Bean
    @ConditionalOnMissingBean(HybridKeyManager.class)
    public HybridKeyManager hybridKeyManager(InCryptoProperties properties) {
        return new HybridKeyManager(properties);
    }

    /** 创建每请求 CEK 的信封加解密服务。 */
    @Bean
    @ConditionalOnMissingBean(HybridCryptoService.class)
    public HybridCryptoService hybridCryptoService() {
        return new HybridCryptoService();
    }

    /** 按唯一配置前缀装配公钥端点；关闭端点不关闭已注解请求的解密。 */
    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnProperty(prefix = InCryptoProperties.Hybrid.PREFIX,
            name = InCryptoProperties.Hybrid.PUBLIC_KEY_ENDPOINT_ENABLED,
            havingValue = InCryptoProperties.Hybrid.VALUE_ENABLED, matchIfMissing = true)
    @ConditionalOnMissingBean(HybridPublicKeyController.class)
    public HybridPublicKeyController hybridPublicKeyController(HybridKeyManager hybridKeyManager) {
        return new HybridPublicKeyController(hybridKeyManager);
    }
}
