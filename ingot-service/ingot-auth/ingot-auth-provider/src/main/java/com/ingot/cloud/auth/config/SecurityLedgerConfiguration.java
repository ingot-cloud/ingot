package com.ingot.cloud.auth.config;

import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties;
import java.util.stream.Collectors;
import com.ingot.cloud.auth.ledger.*;
import com.ingot.cloud.auth.service.biz.OrganizationTokenIssuer;
import com.ingot.cloud.auth.service.biz.StrictOrganizationTokenVerifier;
import com.ingot.cloud.iam.api.rpc.RemoteIamOrganizationService;
import com.ingot.framework.security.core.InSecurityProperties;
import com.ingot.framework.commons.model.security.LedgerStorageMode;
import com.ingot.framework.commons.model.security.PasswordStorageMode;
import com.ingot.framework.security.oauth2.server.authorization.SecurityLedgerStorageConfiguration;
import com.ingot.framework.security.oauth2.server.authorization.SecurityLedgerStorageProperties;
import com.ingot.framework.security.oauth2.server.authorization.authentication.AuthenticatedMemberBinder;
import com.ingot.framework.security.oauth2.server.authorization.session.concurrency.SessionConcurrencyPolicyResolver;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * <p>Auth运行时唯一身份存储装配；未迁移或不满足一致性门禁时不能启动认证。</p>
 * @author jy
 * @since 1.0.0
 */
@Configuration(proxyBeanMethods = false)
@Import(SecurityLedgerStorageConfiguration.class)
@org.springframework.scheduling.annotation.EnableScheduling
@EnableConfigurationProperties({SecurityRetentionProperties.class, LedgerProperties.class, AuthorityServiceProperties.class, com.ingot.framework.security.oauth2.server.authorization.SecurityMutationPeerProperties.class})
public class SecurityLedgerConfiguration {
    /** 外置加密及索引密钥。 */
    @Bean public LedgerCryptography ledgerCryptography(LedgerProperties properties) {
        return new LedgerCryptography(properties.getCurrentKeyId(), properties.getEncryptionKeys(), properties.getIndexKey());
    }
    /** 所有profile显式选择拓扑；自动空库初始化仍仅限隔离测试，普通部署不执行。 */
    @Bean public JdbcSecurityLedger securityLedger(JdbcTemplate jdbc, PlatformTransactionManager manager,
            LedgerCryptography crypto, LedgerProperties properties, SecurityLedgerStorageProperties storage, Environment environment) {
        boolean isolated = environment.acceptsProfiles(Profiles.of("ledger-isolated-test"));
        if (!isolated && (properties.isIsolatedStandaloneTest() || properties.isInitializeEmptyTestLedger()))
            throw new IllegalStateException("Isolated ledger options require the isolated test profile");
        LedgerStorageMode mode = storage.requiredMode();
        if (properties.isIsolatedStandaloneTest() && mode != LedgerStorageMode.STANDALONE)
            throw new IllegalStateException("Isolated standalone testing requires explicit standalone storage mode");
        var store = new JdbcSecurityLedger(jdbc, manager, new LedgerStorageGuard(jdbc, mode), crypto, properties.getIncarnation(), properties.isClusterOutbox());
        if (isolated && properties.isInitializeEmptyTestLedger()) { store.initializeEmpty(); store.promotePrepared(); }
        store.transaction(tx -> null);
        return store;
    }
    /** 就绪探针持续核对主节点、一致性、时钟与控制代号；失败信息不包含秘密。 */
    @Bean(name = "securityLedgerHealthIndicator") public org.springframework.boot.actuate.health.HealthIndicator securityLedgerHealth(JdbcSecurityLedger ledger) {
        return () -> {
            try { ledger.transaction(tx -> null); return org.springframework.boot.actuate.health.Health.up().build(); }
            catch (RuntimeException unavailable) { return org.springframework.boot.actuate.health.Health.down().build(); }
        };
    }
    /** 固定服务端应用注册，空注册属于部署错误。 */
    @Bean public LedgerBffSettings ledgerBffSettings(LedgerProperties properties) {
        if (properties.getApps().isEmpty()) throw new IllegalStateException("BFF ledger application registrations are required");
        if (!properties.getCompactBffApps().isEmpty() && !properties.isRecoveryErasureEnabled())
            throw new IllegalStateException("BFF v2 requires recovery erasure");
        return new LedgerBffSettings(properties.getApps(), properties.getMaxActiveTransactions(), properties.getTransactionSeconds(),
                properties.getRecoverySeconds(), properties.getSessionSeconds(), properties.getCompactBffApps());
    }
    /** OAuth授权、凭据登记和在线身份共享同一数据库事务。 */
    @Bean public LedgerAuthorizations ledgerAuthorizations(JdbcSecurityLedger store, RegisteredClientRepository clients,
            AuthenticatedMemberBinder binder, SessionConcurrencyPolicyResolver policies, LedgerBffSettings settings, LedgerProperties properties,
            com.ingot.framework.security.oauth2.server.authorization.SecurityMutationTransport transport) {
        var authorizations = new LedgerAuthorizations(store, new LedgerAuthorizationCodec(clients), clients, binder, policies,
                settings.apps().values().stream().map(LedgerBffSettings.App::clientId).collect(Collectors.toSet()));
        authorizations.setProjectionWritesEnabled(properties.isProjectionWritesEnabled());
        authorizations.setGrace(new LedgerPasswordGrace(store, transport));
        return authorizations;
    }
    /** 在线管理查询也使用账本。 */
    @Bean public LedgerOnlineTokens ledgerOnlineTokens(LedgerAuthorizations authorizations) { return new LedgerOnlineTokens(authorizations); }
    /** 稳定持久JWK，Redis副本丢失不会生成另一身份权威。 */
    @Bean public LedgerSigningKeys ledgerSigningKeys(JdbcSecurityLedger store, InSecurityProperties properties,
                                                      SigningKeyHints hints) {
        var config = properties.getJwk();
        return new LedgerSigningKeys(store, config.getKeyLifetime(), config.getKeyGracePeriod(), config.getPrepareBefore(), hints);
    }

    /** 缺省只使用 JVM 提示，显式开启集群通知才依赖事件总线。 */
    @Bean public SigningKeyHints signingKeyHints(LedgerProperties ledger, InSecurityProperties properties,
            org.springframework.beans.factory.ObjectProvider<com.ingot.framework.eventbus.InvalidationBus> bus) {
        return new SigningKeyHints(ledger.getIncarnation(), properties.getJwk().isClusterEnabled() ? bus.getObject() : null);
    }
    /** 操作签发与结果查询的持久幂等编排。 */
    @Bean public LedgerSwitchIssuance ledgerSwitchIssuance(JdbcSecurityLedger store, LedgerAuthorizations authorizations,
            StrictOrganizationTokenVerifier verifier, RemoteIamOrganizationService iam, OrganizationTokenIssuer issuer) {
        return new LedgerSwitchIssuance(store, authorizations, verifier, iam, issuer);
    }
    /** BFF会话提交和注销与Auth代次处于同一事务。 */
    @Bean public LedgerBffTransactions ledgerBffTransactions(JdbcSecurityLedger store, LedgerAuthorizations authorizations,
            LedgerSwitchIssuance switches, StrictOrganizationTokenVerifier verifier, RemoteIamOrganizationService iam, LedgerBffSettings settings) {
        return new LedgerBffTransactions(store, authorizations, switches, verifier, iam, settings);
    }
    /** 内部服务签名校验器，禁止仅凭来源头放行。 */
    @Bean public AuthorityServiceVerifier authorityServiceVerifier(AuthorityServiceProperties properties) { return new AuthorityServiceVerifier(properties); }
    /** 密码证明先后两次校验同一撤销代次。 */
    @Bean public LedgerCredentialAdmission ledgerCredentialAdmission(JdbcSecurityLedger store,
            @org.springframework.beans.factory.annotation.Value(PasswordStorageMode.PROPERTY) String mode) {
        return new LedgerCredentialAdmission(store, PasswordStorageMode.getEnum(mode));
    }
    /** 预授权上下文不得从Redis或HttpSession恢复为身份权威。 */
    @Bean public LedgerPreAuthorizationSessions ledgerPreAuthorizationSessions(JdbcSecurityLedger store) { return new LedgerPreAuthorizationSessions(store); }
    /** 范围撤销使用账本epoch，而非先枚举Redis会话。 */
    @Bean public LedgerSessionRevocations ledgerSessionRevocations(LedgerAuthorizations authorizations,
            org.springframework.beans.factory.ObjectProvider<com.ingot.framework.security.oauth2.server.authorization.session.SessionRevocationListener> listeners) {
        return new LedgerSessionRevocations(authorizations, listeners.orderedStream().toList());
    }
    /** 双向服务能力必须由外置独立密钥配置。 */
    @Bean public com.ingot.framework.security.oauth2.server.authorization.SecurityMutationTransport securityMutationTransport(
            com.ingot.framework.security.oauth2.server.authorization.SecurityMutationPeerProperties properties) {
        return new com.ingot.framework.security.oauth2.server.authorization.SecurityMutationTransport(properties);
    }
    /** 跨库终态查询发生在持有Auth行锁之外。 */
    @Bean public LedgerMutationFences ledgerMutationFences(JdbcSecurityLedger store, LedgerAuthorizations authorizations,
            com.ingot.framework.security.oauth2.server.authorization.SecurityMutationTransport transport,
            SecurityRetentionProperties retention) {
        return new LedgerMutationFences(store, authorizations, transport::result, retention);
    }
    /** 回执复用清理线程，始终避开原投递与阻断收敛通道。 */
    @Bean public LedgerMutationConfirmations ledgerMutationConfirmations(JdbcSecurityLedger store,
            LedgerMutationFences mutations, SecurityRetentionProperties retention,
            com.ingot.framework.security.oauth2.server.authorization.SecurityMutationTransport transport) {
        return new LedgerMutationConfirmations(store, mutations, transport::confirm, retention);
    }
    /** Redis只写非敏感派生索引；认证不读取该副本。 */
    @Bean public LedgerProjections ledgerProjections(JdbcSecurityLedger ledger, LedgerAuthorizations authorizations,
            RegisteredClientRepository clients, org.springframework.data.redis.core.StringRedisTemplate redis, LedgerProperties properties) {
        return new LedgerProjections(ledger, authorizations, new LedgerAuthorizationCodec(clients), redis, properties.getIncarnation());
    }
    /** 派生副本投递具备独立线程，不改变TSS默认调度器。 */
    @Bean(name = LedgerReconciler.PROJECTION_SCHEDULER, destroyMethod = "shutdownNow")
    public java.util.concurrent.ScheduledExecutorService securityLedgerProjectionScheduler() {
        return java.util.concurrent.Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = java.util.concurrent.Executors.defaultThreadFactory().newThread(task);
            thread.setName(LedgerReconciler.PROJECTION_SCHEDULER); return thread;
        });
    }
    /** 审计具备独立线程；使用ScheduledExecutorService保留TSS默认调度器的原装配。 */
    @Bean(name = LedgerReconciler.AUDIT_SCHEDULER, destroyMethod = "shutdownNow")
    public java.util.concurrent.ScheduledExecutorService securityLedgerAuditScheduler() {
        return java.util.concurrent.Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = java.util.concurrent.Executors.defaultThreadFactory().newThread(task);
            thread.setName(LedgerReconciler.AUDIT_SCHEDULER); return thread;
        });
    }
    /** 不经过可丢弃的内存发布队列，接纳失败保留原outbox与eventId。 */
    @Bean public LedgerAuditOutbox ledgerAuditOutbox(
            org.springframework.beans.factory.ObjectProvider<com.ingot.cloud.security.api.rpc.RemoteSecurityEventService> remotes,
            org.springframework.beans.factory.ObjectProvider<com.ingot.framework.security.recording.config.SecurityEventProperties> settings) {
        return new LedgerAuditOutbox(record -> {
            var properties = settings.getIfAvailable(); var remote = remotes.getIfAvailable();
            if (properties == null || !properties.isEnabled() || remote == null)
                throw new org.springframework.dao.DataAccessResourceFailureException("Durable audit delivery unavailable");
            var delivered = new com.ingot.framework.security.recording.transport.feign.FeignSecurityEventTransport(remote).deliverBatch(java.util.List.of(record));
            if (!delivered.success() || delivered.acceptedCount() != 1)
                throw new org.springframework.dao.DataAccessResourceFailureException("Durable audit delivery unconfirmed");
        });
    }
    /** 未交付及节点退出后的持久任务收敛。 */
    @Bean public LedgerReconciler ledgerReconciler(JdbcSecurityLedger store, LedgerAuthorizations authorizations,
            LedgerBffTransactions transactions, RegisteredClientRepository clients, LedgerMutationFences mutations, LedgerAuditOutbox audit, LedgerProjections projections,
            SecurityRetentionProperties retention) {
        return new LedgerReconciler(store, authorizations, transactions, new LedgerAuthorizationCodec(clients), mutations, audit, projections, retention);
    }
    /** 使用 Spring 已绑定并校验的布尔开关，确保每个节点恰有一种调度入口。 */
    @Bean public LedgerOutboxSchedule ledgerOutboxSchedule(JdbcSecurityLedger store, LedgerReconciler reconciler,
            LedgerProperties properties, org.springframework.beans.factory.ObjectProvider<MeterRegistry> meters) {
        if (properties.isAdaptiveOutbox())
            return new LedgerOutboxScheduler(store, reconciler, meters.getIfAvailable(() -> io.micrometer.core.instrument.Metrics.globalRegistry));
        return new LedgerOutboxSchedule.Fixed(reconciler);
    }

    /** 保留回收独立调度，不与会话安全操作竞争执行线程。 */
    @Bean(name = LedgerRetention.SCHEDULER, destroyMethod = "shutdownNow")
    public java.util.concurrent.ScheduledExecutorService securityLedgerRetentionScheduler() {
        return java.util.concurrent.Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = java.util.concurrent.Executors.defaultThreadFactory().newThread(task);
            thread.setName(LedgerRetention.SCHEDULER); return thread;
        });
    }
    /** 恢复期扫描不与物理清理共享单线程的等待队列。 */
    @Bean(name = LedgerRecoveryErasure.SCHEDULER, destroyMethod = "shutdownNow")
    public java.util.concurrent.ScheduledExecutorService securityLedgerRecoveryScheduler() {
        return java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name(LedgerRecoveryErasure.SCHEDULER).factory());
    }

    /** 恢复材料按独立开关擦除，不占用安全任务通道。 */
    @Bean public LedgerRecoveryErasure ledgerRecoveryErasure(JdbcSecurityLedger store, LedgerBffTransactions transactions,
                                                              LedgerProperties properties) {
        return new LedgerRecoveryErasure(store, transactions, properties);
    }

    /** 只删除已过凭据截止与安全保留边界的密文，不清理永久撤销fence。 */
    @Bean public LedgerRetention ledgerRetention(JdbcSecurityLedger store, SecurityRetentionProperties retention,
            LedgerProperties ledger, LedgerBffTransactions transactions) {
        if (retention.isConfirmationEnabled() && !retention.isProofWritesEnabled())
            throw new IllegalStateException("Auth confirmation requires compatible proof writes");
        if (retention.isProjectionExited() && ledger.isProjectionWritesEnabled()) {
            throw new IllegalStateException("Projection producer is still enabled");
        }
        return new LedgerRetention(store, retention, transactions);
    }
}
