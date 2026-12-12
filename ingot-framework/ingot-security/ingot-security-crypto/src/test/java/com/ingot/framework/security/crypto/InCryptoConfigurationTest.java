package com.ingot.framework.security.crypto;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;

import com.ingot.framework.security.crypto.annotation.InCryptoHybridContext;
import com.ingot.framework.security.crypto.h2.H2KeySetRegistry;
import com.ingot.framework.security.crypto.h2.H2TestMaterial;
import com.ingot.framework.security.crypto.web.HybridPublicKeyController;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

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
    void refreshUsesNewEnvironmentImmediatelyAndKeepsLastGoodSnapshot() {
        context.run(application -> {
            var registry = application.getBean(H2KeySetRegistry.class);
            long now = Instant.now().getEpochSecond();
            H2TestMaterial next = H2TestMaterial.sm2(now);
            next.sign(2, now - 60, now - 60, now + 3600);
            String key = InCryptoProperties.Hybrid.PREFIX + ".key-set";
            TestPropertyValues.of(next.propertyValues()).applyTo(application.getEnvironment());
            application.publishEvent(new EnvironmentChangeEvent(Set.of(key)));
            assertThat(registry.current().generation()).isEqualTo(2);
            var accepted = registry.current();
            TestPropertyValues.of(key + "=invalid").applyTo(application.getEnvironment());
            application.publishEvent(new EnvironmentChangeEvent(Set.of(key)));
            assertThat(registry.current()).isSameAs(accepted);
        });
    }

    @Test
    void missingKeySetRefusesStartup() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(InCryptoConfiguration.class))
                .run(application -> assertThat(application).hasFailed());
    }

    @Test
    void refusesIncompatibleMarkedMappingsAtStartup() {
        var mvc = context.withConfiguration(AutoConfigurations.of(WebMvcAutoConfiguration.class));
        mvc.withUserConfiguration(Compatible.class).run(app -> assertThat(app).hasNotFailed());
        for (Class<?> handler : new Class<?>[]{Multipart.class, Download.class, Stream.class}) {
            mvc.withUserConfiguration(handler).run(app -> {
                assertThat(app).hasFailed();
                assertThat(app.getStartupFailure()).hasStackTraceContaining("h2").hasStackTraceContaining(handler.getSimpleName());
            });
        }
    }

    /** 普通上传保持可用，标记接口可返回 JSON。 */
    @RestController
    static class Compatible {
        @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
        void upload() {}
        @InCryptoHybridContext
        @PostMapping(value = "/json", produces = MediaType.APPLICATION_JSON_VALUE)
        String json() { return "{}"; }
    }

    /** 类级标记同样限制上传。 */
    @RestController
    @InCryptoHybridContext
    static class Multipart {
        @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
        void upload() {}
    }

    /** 不支持返回下载内容。 */
    @RestController
    static class Download {
        @InCryptoHybridContext
        @PostMapping(value = "/download", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
        byte[] download() { return null; }
    }

    /** 未声明 produces 的流式返回也应拒绝。 */
    @RestController
    static class Stream {
        @InCryptoHybridContext
        @PostMapping("/stream")
        StreamingResponseBody stream() { return null; }
    }
}
