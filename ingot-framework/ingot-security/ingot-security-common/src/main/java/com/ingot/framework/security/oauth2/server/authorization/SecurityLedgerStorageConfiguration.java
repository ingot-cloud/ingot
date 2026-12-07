package com.ingot.framework.security.oauth2.server.authorization;

import com.ingot.framework.commons.model.security.LedgerStorageMode;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * <p>为Auth和IAM绑定相同的必填拓扑，在属性绑定前拒绝Spring宽松枚举别名。</p>
 * @author jy
 * @since 1.0.0
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties
public class SecurityLedgerStorageConfiguration {
    /** 校验最高优先级的原始配置，防止严格转换失败后Binder回退到宽松枚举转换。 */
    @Bean
    public SecurityLedgerStorageProperties securityLedgerStorageProperties(Environment environment) {
        var properties = new SecurityLedgerStorageProperties();
        properties.setStorageMode(LedgerStorageMode.getEnum(environment.getProperty(SecurityLedgerStorageProperties.STORAGE_MODE_PROPERTY)));
        properties.requiredMode();
        return properties;
    }
}
