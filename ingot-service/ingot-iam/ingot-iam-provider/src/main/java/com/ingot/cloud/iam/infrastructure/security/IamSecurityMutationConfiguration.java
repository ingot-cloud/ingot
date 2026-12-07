package com.ingot.cloud.iam.infrastructure.security;

import com.ingot.framework.commons.model.security.LedgerStorageMode;
import com.ingot.framework.security.oauth2.server.authorization.SecurityLedgerStorageConfiguration;
import com.ingot.framework.security.oauth2.server.authorization.SecurityLedgerStorageProperties;

import com.ingot.framework.security.oauth2.server.authorization.*;
import com.ingot.framework.security.account.domain.port.outbound.SessionRevocationPort;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * <p>IAM必须装配真实安全变更协议，不能回退提交后失败吞没的撤销适配器。</p>
 * @author jy
 * @since 1.0.0
 */
@Configuration(proxyBeanMethods = false) @EnableScheduling
@org.springframework.context.annotation.Import(SecurityLedgerStorageConfiguration.class)
@EnableConfigurationProperties(SecurityMutationPeerProperties.class)
public class IamSecurityMutationConfiguration {
    /** IAM不能意外装配仅本地事务的回退端口，否则启动失败。 */
    @Bean public org.springframework.beans.factory.SmartInitializingSingleton durableAccountMutationRequired(
            com.ingot.framework.security.account.domain.port.outbound.AccountMutationPort mutations) {
        return () -> {
            if (!(mutations instanceof IamSecurityMutations))
                throw new IllegalStateException("IAM requires its durable account mutation boundary");
        };
    }
    /** 显式拓扑决定GR专属检查；所有模式保留持久性与UTC，不读取异步副本兜底。 */
    @Bean public IamMutationStorageGuard iamMutationStorageGuard(org.springframework.jdbc.core.JdbcTemplate jdbc,
            SecurityMutationPeerProperties properties, SecurityLedgerStorageProperties storage, org.springframework.core.env.Environment environment) {
        if (properties.isIsolatedStandaloneTest() && !environment.acceptsProfiles(org.springframework.core.env.Profiles.of("ledger-isolated-test")))
            throw new IllegalStateException("Isolated mutation storage requires an isolated test profile");
        LedgerStorageMode mode = storage.requiredMode();
        if (properties.isIsolatedStandaloneTest() && mode != LedgerStorageMode.STANDALONE)
            throw new IllegalStateException("Isolated standalone testing requires explicit standalone storage mode");
        var guard = new IamMutationStorageGuard(jdbc, mode);
        guard.verify();
        jdbc.queryForObject("SELECT COUNT(*) FROM iam_security_mutation WHERE 1=0", Long.class);
        return guard;
    }
    /** IAM结果查询只有持久主节点满足一致性门禁时才就绪。 */
    @Bean(name = "securityMutationHealthIndicator") public org.springframework.boot.actuate.health.HealthIndicator securityMutationHealth(IamMutationStorageGuard guard) {
        return () -> {
            try { guard.verify(); return org.springframework.boot.actuate.health.Health.up().build(); }
            catch (RuntimeException unavailable) { return org.springframework.boot.actuate.health.Health.down().build(); }
        };
    }
    /** 不允许缺少双向服务认证配置。 */
    @Bean public SecurityMutationTransport securityMutationTransport(SecurityMutationPeerProperties properties) { return new SecurityMutationTransport(properties); }
    /** 已完成的持久阻断代替旧的提交后RPC；遗漏新边界时拒绝成功。 */
    @Bean @Primary public SessionRevocationPort iamSessionRevocationPort(IamSecurityMutations mutations) {
        return (id, reason, actor) -> {
            if (!mutations.enlisted(id)) throw new org.springframework.dao.DataAccessResourceFailureException("A durable IAM security mutation is required");
            return 0;
        };
    }
}
