package com.ingot.cloud.auth.client;

import com.ingot.cloud.auth.config.AuthorizationServerConfig;
import com.ingot.cloud.auth.ledger.LedgerPreAuthorizationSessions;
import com.ingot.framework.security.oauth2.server.authorization.config.annotation.web.configuration.InOAuth2AuthorizationServerConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <p>缺少账本时 Auth 必须启动失败，旧授权服务只允许独立框架使用方显式选择。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class LegacyAuthorizationIsolationTest {
    @Test
    void redisAuthorityIsNeverAnImplicitFallbackAndConsentIsUnaffected() {
        var framework = new ApplicationContextRunner()
                .withInitializer(context -> context.addBeanFactoryPostProcessor(factory -> {
                    for (String name : factory.getBeanDefinitionNames()) {
                        factory.getBeanDefinition(name).setLazyInit(true);
                    }
                }))
                .withUserConfiguration(InOAuth2AuthorizationServerConfiguration.class);
        framework.run(context -> {
            assertThat(context).doesNotHaveBean("authorizationService");
            assertThat(context.containsBeanDefinition("authorizationConsentService")).isTrue();
        });
        framework.withPropertyValues("ingot.security.legacy-redis-authorization-enabled=true")
                .run(context -> assertThat(context.containsBeanDefinition("authorizationService")).isTrue());
    }

    @Test
    void authNeedsItsLedgerEvenWithLegacyOption() {
        new ApplicationContextRunner().withUserConfiguration(AuthorizationServerConfig.class)
                .withPropertyValues("ingot.security.legacy-redis-authorization-enabled=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining(LedgerPreAuthorizationSessions.class.getName());
                });
    }
}
