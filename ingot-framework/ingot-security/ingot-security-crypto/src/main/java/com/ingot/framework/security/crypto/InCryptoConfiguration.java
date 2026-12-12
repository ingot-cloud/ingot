package com.ingot.framework.security.crypto;

import com.ingot.framework.security.crypto.h2.H2KeyMaterial;
import com.ingot.framework.security.crypto.h2.H2KeySetRegistry;
import com.ingot.framework.security.crypto.h2.H2MappingValidator;
import com.ingot.framework.security.crypto.h2.H2TransportFilter;
import com.ingot.framework.security.crypto.web.HybridPublicKeyController;
import com.ingot.framework.security.replay.ReplayGuard;
import com.ingot.framework.security.replay.ReplayProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * h2 传输加密的自动配置。清单首次加载失败时拒绝启动。
 */
@AutoConfiguration
@EnableConfigurationProperties(InCryptoProperties.class)
public class InCryptoConfiguration {

    /** 从 Spring 环境加载清单，并在配置生效后原子替换。 */
    @Bean
    @ConditionalOnMissingBean(H2KeySetRegistry.class)
    public H2KeySetRegistry h2KeySetRegistry(Environment environment) {
        return H2KeySetRegistry.fromEnvironment(environment);
    }

    /** MVC 完成映射注册后检查所有标记接口。 */
    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public H2MappingValidator h2MappingValidator(ObjectProvider<RequestMappingHandlerMapping> mappings) {
        return new H2MappingValidator(mappings);
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnMissingBean(HybridPublicKeyController.class)
    public HybridPublicKeyController hybridPublicKeyController(H2KeySetRegistry registry) {
        return new HybridPublicKeyController(registry);
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public FilterRegistrationBean<H2TransportFilter> h2TransportFilter(InCryptoProperties properties,
                                                                        H2KeySetRegistry keySetRegistry,
                                                                        ObjectProvider<ReplayGuard> replayGuard,
                                                                        ObjectProvider<ReplayProperties> replayProperties,
                                                                        ObjectProvider<RequestMappingHandlerMapping> handlerMapping) {
        FilterRegistrationBean<H2TransportFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new H2TransportFilter(
                properties,
                new H2KeyMaterial(keySetRegistry),
                replayGuard.getIfAvailable(),
                replayProperties.getIfAvailable(),
                request -> lookup(handlerMapping.getIfAvailable(), request)));
        registration.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 50);
        return registration;
    }

    private static HandlerMethod lookup(RequestMappingHandlerMapping mapping, jakarta.servlet.http.HttpServletRequest request) {
        if (mapping == null) {
            return null;
        }
        try {
            HandlerExecutionChain chain = mapping.getHandler(request);
            if (chain != null && chain.getHandler() instanceof HandlerMethod method) {
                return method;
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }
}
