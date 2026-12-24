package com.ingot.cloud.iam.application.audit;

import com.ingot.framework.audit.AuditClient;
import com.ingot.framework.audit.AuditSource;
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
class AuditConfiguration {
    @Bean
    AuditClient auditClient(Environment env, JdbcTemplate db) {
        return AuditClient.create(env, db, AuditSource.IAM);
    }
}
