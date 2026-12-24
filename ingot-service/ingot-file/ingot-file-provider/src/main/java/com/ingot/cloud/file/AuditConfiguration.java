package com.ingot.cloud.file;

import com.ingot.framework.audit.AuditClient;
import com.ingot.framework.audit.AuditSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * <p>使用本服务的事务数据源和独立来源凭据。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ingot.file.enabled", havingValue = "true")
class AuditConfiguration {
    @Bean
    AuditClient auditClient(Environment env, JdbcTemplate db) {
        return AuditClient.create(env, db, AuditSource.FILE);
    }
}
