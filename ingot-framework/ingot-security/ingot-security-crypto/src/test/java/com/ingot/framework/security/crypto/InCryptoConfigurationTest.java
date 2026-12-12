package com.ingot.framework.security.crypto;

import com.ingot.framework.security.crypto.h2.H2TestMaterial;
import com.ingot.framework.security.crypto.web.HybridPublicKeyController;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 公钥清单端点随模块启用。旧的 public-key-endpoint-enabled 不能关掉它。缺少清单时拒绝启动。
 */
class InCryptoConfigurationTest {
    private final WebApplicationContextRunner context = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(InCryptoConfiguration.class))
            .withPropertyValues(H2TestMaterial.sm2(System.currentTimeMillis() / 1000L).propertyValues());

    @Test
    void endpointRemainsEnabledByDefault() {
        context.run(application -> assertThat(application).hasSingleBean(HybridPublicKeyController.class));
    }

    @Test
    void retiredSwitchDoesNotDisableTheManifestEndpoint() {
        context.withPropertyValues("ingot.security.crypto.hybrid.public-key-endpoint-enabled=false",
                        "ingot.crypto.hybrid.public-key-endpoint-enabled=true")
                .run(application -> assertThat(application).hasSingleBean(HybridPublicKeyController.class));
    }

    @Test
    void importsFileDoesNotRegisterTheControllerBesideTheBean() throws Exception {
        String imports = new ClassPathResource(
                "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports")
                .getContentAsString(StandardCharsets.UTF_8);
        assertThat(imports).contains("InCryptoConfiguration").doesNotContain("HybridPublicKeyController");
    }

    @Test
    void missingKeySetRefusesStartup() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(InCryptoConfiguration.class))
                .run(application -> assertThat(application).hasFailed());
    }
}
