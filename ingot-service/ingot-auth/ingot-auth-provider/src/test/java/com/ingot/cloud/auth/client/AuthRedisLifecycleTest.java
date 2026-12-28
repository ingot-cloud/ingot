package com.ingot.cloud.auth.client;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.ingot.framework.commons.constants.CacheConstants;
import com.ingot.framework.commons.constants.RedisKeyConstants;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.data.redis.config.InRedisAutoConfiguration;
import com.ingot.framework.security.access.redis.RedisLoginFailureCounter;
import com.ingot.framework.security.access.redis.RedisTempBlockWriter;
import com.ingot.framework.security.account.domain.config.AccountLockSignalProperties;
import com.ingot.framework.security.account.domain.model.AccountLockSignal;
import com.ingot.framework.security.account.domain.port.outbound.redis.RedisAccountLockSignalAdapter;
import com.ingot.framework.security.account.domain.support.AfterCommitActions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.autoconfigure.cache.CacheManagerCustomizers;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证客户端失效事务、入口计数与账号锁信号的实际 Redis 期限。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named = "P3_REDIS_PORT", matches = "[0-9]+")
@EnabledIfEnvironmentVariable(named = "LEDGER_TEST_JDBC_URL", matches = ".+/ingot_ledger_test.*")
class AuthRedisLifecycleTest {
    private final String id = UUID.randomUUID().toString();
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private TransactionTemplate tx;

    @BeforeEach
    void connect() {
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("P3_REDIS_PORT")));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        tx = new TransactionTemplate(new DataSourceTransactionManager(new DriverManagerDataSource(
                System.getenv("LEDGER_TEST_JDBC_URL"), "root", System.getenv("LEDGER_TEST_JDBC_PASSWORD"))));
    }

    @AfterEach
    void close() {
        factory.destroy();
    }

    @Test
    void clientListHasWriteTtlAndAllAliasesAreInvalidatedOnlyOnCommit() {
        new ApplicationContextRunner()
                .withBean(LettuceConnectionFactory.class, () -> factory)
                .withBean(CacheManagerCustomizers.class, () -> new CacheManagerCustomizers(List.of()))
                .withUserConfiguration(InRedisAutoConfiguration.class)
                .run(context -> {
                    var manager = context.getBean(CacheManager.class);
                    var cache = manager.getCache(CacheConstants.CLIENT_DETAILS);
                    var invalidator = new ClientCacheInvalidator(manager);
                    List<String> keys = List.of("list", id, id + "-old", id + "-new");
                    String list = "in:client_details:list";
                    assertFalse(redis.hasKey(list));
                    keys.forEach(key -> cache.put(key, "fixture"));
                    assertTrue(redis.getExpire(list) > 295 && redis.getExpire(list) <= 300);
                    redis.expire(list, Duration.ofSeconds(10));
                    assertEquals("fixture", cache.get("list", String.class));
                    assertTrue(redis.getExpire(list) <= 10);
                    tx.executeWithoutResult(status -> {
                        invalidator.evictAfterCommit(id, id + "-old", id + "-new");
                        status.setRollbackOnly();
                    });
                    keys.forEach(key -> assertNotNull(cache.get(key)));
                    tx.executeWithoutResult(status -> {
                        invalidator.evictAfterCommit(id, id + "-old", id + "-new");
                        keys.forEach(key -> assertNotNull(cache.get(key)));
                    });
                    keys.forEach(key -> assertNull(cache.get(key)));
                });
    }

    @Test
    void clientCacheDoesNotAcceptAZeroLifetime() {
        new ApplicationContextRunner()
                .withBean(LettuceConnectionFactory.class, () -> factory)
                .withBean(CacheManagerCustomizers.class, () -> new CacheManagerCustomizers(List.of()))
                .withPropertyValues("ingot.security.client-cache-ttl=0s")
                .withUserConfiguration(InRedisAutoConfiguration.class)
                .run(context -> assertInstanceOf(IllegalArgumentException.class,
                        org.springframework.core.NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure())));
    }

    @Test
    void countersResetIndividuallyAndBothWritersCanOnlyExtendBlocks() {
        var counter = new RedisLoginFailureCounter(redis);
        String ip = "in:sec:lf:ip:" + id;
        String device = "in:sec:lf:dv:" + id;
        assertEquals(1L, counter.increment(ip, Duration.ofMinutes(1)));
        assertTrue(redis.getExpire(ip) > 55 && redis.getExpire(ip) <= 60);
        redis.expire(ip, Duration.ofSeconds(10));
        assertEquals(2L, counter.increment(ip, Duration.ofMinutes(1)));
        assertTrue(redis.getExpire(ip) > 0 && redis.getExpire(ip) <= 10);
        counter.increment(device, Duration.ofMinutes(1));
        counter.reset(ip);
        assertTrue(redis.hasKey(device));
        assertFalse(redis.hasKey(ip));
        var blocks = new RedisTempBlockWriter(redis);
        assertTrue(blocks.tryBlockFirst("ip", id, Duration.ofSeconds(900)));
        assertFalse(blocks.tryBlockFirst("ip", id, Duration.ofSeconds(3600)));
        blocks.block("ip", id, Duration.ofSeconds(900));
        var ttl = redis.getExpire(RedisKeyConstants.Gateway.tempBlockKey("ip", id));
        assertTrue(ttl > 3590 && ttl <= 3600);
    }

    @Test
    void renamedLockKeepsDeadlineAndRollbackKeepsBothSignals() {
        var signals = new RedisAccountLockSignalAdapter(redis, new AccountLockSignalProperties());
        long uid = UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE;
        var type = UserTypeEnum.APP;
        var lock = new AccountLockSignal(uid, type, id, null);
        String key = RedisKeyConstants.AccountLock.uidKey(type.getValue(), uid);
        tx.executeWithoutResult(status -> {
            AfterCommitActions.run(() -> signals.writeLocked(lock));
            assertFalse(redis.hasKey(key));
        });
        assertTrue(redis.getExpire(key) > 2591990 && redis.getExpire(key) <= 2592000);
        tx.executeWithoutResult(status -> {
            AfterCommitActions.run(() -> signals.clearLocked(lock));
            status.setRollbackOnly();
        });
        assertTrue(signals.isLockedByUsername(type, id));
        var renamed = new AccountLockSignal(uid, type, id + "-new", null);
        redis.expire(key, Duration.ofSeconds(10));
        tx.executeWithoutResult(status -> {
            AfterCommitActions.run(() -> signals.rename(type, uid, id, renamed.username()));
            assertTrue(signals.isLockedByUsername(type, id));
        });
        assertFalse(signals.isLockedByUsername(type, id));
        assertTrue(signals.isLockedByUsername(type, renamed.username()));
        String byName = RedisKeyConstants.AccountLock.nameKey(type.getValue(), renamed.username());
        assertTrue(redis.getExpire(byName) > 0 && redis.getExpire(byName) <= 10);
        tx.executeWithoutResult(status -> AfterCommitActions.run(() -> signals.clearLocked(renamed)));
        assertFalse(redis.hasKey(key));
        assertFalse(redis.hasKey(byName));
        signals.writeLocked(new AccountLockSignal(uid, type, id, LocalDateTime.now(ZoneOffset.UTC).plusNanos(1300000000)));
        long ttl = redis.getExpire(key, TimeUnit.MILLISECONDS);
        assertTrue(ttl > 1000 && ttl <= 2000);
        redis.opsForValue().set(key, LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1).toString(), Duration.ofSeconds(1));
        assertFalse(signals.isLockedByUserId(type, uid));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "P3_FAULT_PORT", matches = "[0-9]+")
    void noEvictionWriteRejection() {
        var limited = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("P3_FAULT_PORT")));
        limited.afterPropertiesSet();
        try {
            var blocked = new StringRedisTemplate(limited);
            assertEquals(0L, new RedisLoginFailureCounter(blocked).increment("in:sec:lf:ip:" + id, Duration.ofMinutes(1)));
            assertFalse(new RedisTempBlockWriter(blocked).tryBlockFirst("ip", id, Duration.ofSeconds(900)));
            var signals = new RedisAccountLockSignalAdapter(blocked, new AccountLockSignalProperties());
            signals.writeLocked(new AccountLockSignal(1001L, UserTypeEnum.APP, id, null));
            assertFalse(signals.isLockedByUsername(UserTypeEnum.APP, id));
        } finally {
            limited.destroy();
        }
    }
}
