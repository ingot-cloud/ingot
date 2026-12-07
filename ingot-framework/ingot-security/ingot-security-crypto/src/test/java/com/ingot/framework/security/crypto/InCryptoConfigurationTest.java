package com.ingot.framework.security.crypto;

import com.ingot.framework.security.crypto.hybrid.HybridKeyManager;
import com.ingot.framework.security.crypto.web.HybridPublicKeyController;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <p>验证属性绑定和端点条件使用同一前缀，端点关闭不影响密钥管理。</p>
 * @author jy
 * @since 1.0.0
 */
class InCryptoConfigurationTest {
    private final WebApplicationContextRunner context = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(InCryptoConfiguration.class));

    @Test
    void endpointRemainsEnabledByDefault() {
        context.run(application -> assertThat(application).hasSingleBean(HybridPublicKeyController.class));
    }

    @Test
    void canonicalSwitchDisablesOnlyPublicEndpoint() {
        context.withPropertyValues("ingot.security.crypto.hybrid.public-key-endpoint-enabled=false")
                .run(application -> {
                    assertThat(application).doesNotHaveBean(HybridPublicKeyController.class)
                            .hasSingleBean(HybridKeyManager.class);
                    assertThat(application.getBean(InCryptoProperties.class).getHybrid().isPublicKeyEndpointEnabled()).isFalse();
                });
    }

    @Test
    void obsoletePrefixCannotOverrideCanonicalSwitch() {
        context.withPropertyValues("ingot.security.crypto.hybrid.public-key-endpoint-enabled=false",
                        "ingot.crypto.hybrid.public-key-endpoint-enabled=true")
                .run(application -> assertThat(application).doesNotHaveBean(HybridPublicKeyController.class));
    }
}
