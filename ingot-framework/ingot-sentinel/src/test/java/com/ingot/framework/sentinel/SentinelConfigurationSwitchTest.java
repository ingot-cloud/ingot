package com.ingot.framework.sentinel;

import com.alibaba.cloud.sentinel.feign.SentinelFeignAutoConfiguration;
import com.ingot.framework.sentinel.feign.SentinelFeignBuilder;
import feign.Feign;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.openfeign.FeignClientFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <p>同时加载自有与 Alibaba 装配，验证关闭配置不会被后续默认实现补装。</p>
 * @author jy
 * @since 1.0.0
 */
class SentinelConfigurationSwitchTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withBean(FeignClientFactory.class, FeignClientFactory::new)
            .withConfiguration(AutoConfigurations.of(SentinelAutoConfiguration.class, SentinelFeignAutoConfiguration.class));

    @Test
    void repositoryBuilderIsEnabledByDefault() {
        context.run(application -> assertThat(application.getBean(Feign.Builder.class)).isInstanceOf(SentinelFeignBuilder.class));
    }

    @Test
    void disablingCanonicalSwitchDoesNotActivateLegacyFallback() {
        context.withPropertyValues("spring.cloud.openfeign.sentinel.enabled=false")
                .run(application -> assertThat(application).doesNotHaveBean(Feign.Builder.class));
    }
}
