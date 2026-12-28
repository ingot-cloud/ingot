package com.ingot.cloud.gateway.security;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.ingot.framework.commons.constants.RedisKeyConstants.Gateway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>验证挑战令牌的唯一消费、违规窗口和跨策略封禁期限。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named = "P3_REDIS_PORT", matches = "[0-9]+")
class GatewayRedisLifecycleTest {
    @Test
    @SuppressWarnings("unchecked")
    void challengesViolationsAndBlocksRespectDeadlines() {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("P3_REDIS_PORT")));
        factory.afterPropertiesSet();
        try {
            var redis = new StringRedisTemplate(factory);
            ObjectProvider<ReactiveStringRedisTemplate> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(new ReactiveStringRedisTemplate(factory));
            var passes = new PassTokenStore(provider);
            var blocks = new TempBlockStore(provider);
            var violations = new ViolationCounter(provider);
            passes.init();
            blocks.init();
            violations.init();
            String id = UUID.randomUUID().toString();
            String token = passes.issue(id, 300, 2).block();
            String key = Gateway.passTokenKey(id, token);
            assertTrue(redis.getExpire(key) > 295 && redis.getExpire(key) <= 300);
            redis.expire(key, Duration.ofSeconds(10));
            assertTrue(passes.consume(id, token).block());
            assertTrue(redis.getExpire(key) > 0 && redis.getExpire(key) <= 10);
            assertEquals(1L, Flux.range(0, 16).flatMap(i -> passes.consume(id, token))
                    .filter(Boolean.TRUE::equals).count().block());
            assertFalse(redis.hasKey(key));
            redis.opsForValue().set(key, "1");
            try {
                assertFalse(passes.consume(id, token).block());
            } finally {
                redis.delete(key);
            }

            String counter = Gateway.violationKey("ip", id, "rule");
            assertEquals(1L, violations.incr("ip", id, "rule", Duration.ofSeconds(60)).block());
            redis.expire(counter, Duration.ofSeconds(10));
            assertEquals(2L, violations.incr("ip", id, "rule", Duration.ofSeconds(60)).block());
            assertTrue(redis.getExpire(counter) > 0 && redis.getExpire(counter) <= 10);
            String block = Gateway.tempBlockKey("ip", id);
            assertEquals(1L, Flux.range(0, 16)
                    .flatMap(i -> blocks.tryBlockFirst("ip", id, "rule", Duration.ofSeconds(900)))
                    .filter(Boolean.TRUE::equals).count().block());
            assertFalse(blocks.tryBlockFirst("ip", id, "longer", Duration.ofSeconds(3600)).block());
            assertFalse(blocks.tryBlockFirst("ip", id, "shorter", Duration.ofSeconds(90)).block());
            long ttl = redis.getExpire(block, TimeUnit.SECONDS);
            assertTrue(ttl > 3590 && ttl <= 3600);
            assertTrue(blocks.isBlocked("ip", id).block());
        } finally {
            factory.destroy();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    @EnabledIfEnvironmentVariable(named = "P3_FAULT_PORT", matches = "[0-9]+")
    void noEvictionWriteRejectionCannotIssuePassToken() {
        var limited = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("P3_FAULT_PORT")));
        limited.afterPropertiesSet();
        try {
            ObjectProvider<ReactiveStringRedisTemplate> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(new ReactiveStringRedisTemplate(limited));
            var passes = new PassTokenStore(provider);
            passes.init();
            assertThrows(org.springframework.dao.DataAccessException.class, () -> passes.issue("test", 300, 1).block());
        } finally {
            limited.destroy();
        }
    }
}
