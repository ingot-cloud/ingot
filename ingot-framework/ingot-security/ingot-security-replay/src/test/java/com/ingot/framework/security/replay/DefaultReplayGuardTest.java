package com.ingot.framework.security.replay;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.security.replay.store.NonceStore;
import com.ingot.framework.security.replay.store.RedisNonceStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DefaultReplayGuard} 单元测试。
 *
 * @author ingot
 */
class DefaultReplayGuardTest {

    /**
     * 内存实现的 NonceStore，用于隔离 Redis 依赖验证防重放逻辑。
     */
    static class InMemoryNonceStore implements NonceStore {
        private final Set<String> seen = new HashSet<>();

        @Override
        public boolean tryAcquire(String key, Duration ttl) {
            return seen.add(key);
        }
    }

    private DefaultReplayGuard guard(ReplayProperties properties, NonceStore store) {
        return new DefaultReplayGuard(properties, store);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "P3_REDIS_PORT", matches = "[0-9]+")
    void realNonceWindowHasOneWinnerAndNoRenewal() {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("P3_REDIS_PORT")));
        factory.afterPropertiesSet();
        var redis = new StringRedisTemplate(factory);
        var guard = guard(new ReplayProperties(), new RedisNonceStore(redis));
        String nonce = UUID.randomUUID().toString();
        try {
            assertEquals(1, IntStream.range(0, 16).parallel().filter(i -> {
                try {
                    guard.acquire("crypto", nonce, Duration.ofMinutes(10));
                    return true;
                } catch (BizException denied) {
                    return false;
                }
            }).count());
            String crypto = "replay:crypto:" + nonce;
            assertTrue(redis.getExpire(crypto) > 595 && redis.getExpire(crypto) <= 600);
            redis.expire(crypto, Duration.ofSeconds(15));
            assertThrows(BizException.class, () -> guard.acquire("crypto", nonce, Duration.ofMinutes(10)));
            assertTrue(redis.getExpire(crypto) > 0 && redis.getExpire(crypto) <= 15);
            guard.check("future", nonce, System.currentTimeMillis() + 240_000);
            long ttl = redis.getExpire("replay:future:" + nonce);
            assertTrue(ttl > 535 && ttl <= 540);
            guard.check("other", nonce, System.currentTimeMillis());
            assertTrue(redis.getExpire("replay:other:" + nonce) > 295 && redis.getExpire("replay:other:" + nonce) <= 300);
        } finally {
            factory.destroy();
        }
        assertThrows(BizException.class, () -> guard.acquire("crypto", nonce, Duration.ofMinutes(10)));
    }

    @Test
    void futureTimestampKeepsNonceThroughLastAcceptedMillisecond() {
        var properties = new ReplayProperties();
        var ttl = new java.util.concurrent.atomic.AtomicReference<Duration>();
        var guard = guard(properties, (key, value) -> { ttl.set(value); return true; });
        long timestamp = System.currentTimeMillis() + 240_000;
        guard.check("request", "future", timestamp);
        assertTrue(ttl.get().toMillis() > timestamp + properties.getClockSkew().toMillis() - System.currentTimeMillis());
        properties.setWindow(Duration.ofMinutes(15));
        guard.check("request", "longer", timestamp);
        assertEquals(Duration.ofMinutes(15), ttl.get());
        properties.setWindow(Duration.ZERO);
        assertThrows(BizException.class, () -> guard.check("request", "invalid", timestamp));
    }

    @Test
    void firstRequestPasses() {
        DefaultReplayGuard guard = guard(new ReplayProperties(), new InMemoryNonceStore());
        assertDoesNotThrow(() -> guard.check("crypto", "n1", System.currentTimeMillis()));
    }

    @Test
    void duplicateNonceRejected() {
        DefaultReplayGuard guard = guard(new ReplayProperties(), new InMemoryNonceStore());
        long ts = System.currentTimeMillis();
        guard.check("crypto", "n1", ts);
        BizException ex = assertThrows(BizException.class, () -> guard.check("crypto", "n1", ts));
        assertEquals(ReplayErrorCode.REPLAY_NONCE_DUPLICATE.getCode(), ex.getCode());
    }

    @Test
    void expiredTimestampRejected() {
        ReplayProperties properties = new ReplayProperties();
        properties.setClockSkew(Duration.ofMinutes(1));
        DefaultReplayGuard guard = guard(properties, new InMemoryNonceStore());
        long oldTs = System.currentTimeMillis() - Duration.ofMinutes(10).toMillis();
        BizException ex = assertThrows(BizException.class, () -> guard.check("crypto", "n1", oldTs));
        assertEquals(ReplayErrorCode.REPLAY_TIMESTAMP_EXPIRED.getCode(), ex.getCode());
    }

    @Test
    void differentNamespaceIsolated() {
        DefaultReplayGuard guard = guard(new ReplayProperties(), new InMemoryNonceStore());
        long ts = System.currentTimeMillis();
        guard.check("crypto", "n1", ts);
        assertDoesNotThrow(() -> guard.check("sign", "n1", ts));
    }

    @Test
    void disabledSkipsCheck() {
        ReplayProperties properties = new ReplayProperties();
        properties.setEnabled(false);
        DefaultReplayGuard guard = guard(properties, new InMemoryNonceStore());
        long ts = System.currentTimeMillis();
        guard.check("crypto", "n1", ts);
        assertDoesNotThrow(() -> guard.check("crypto", "n1", ts));
    }

    @Test
    void storeUnavailableFailClose() {
        NonceStore failing = (key, ttl) -> {
            throw new IllegalStateException("redis down");
        };
        DefaultReplayGuard guard = guard(new ReplayProperties(), failing);
        BizException ex = assertThrows(BizException.class,
                () -> guard.check("crypto", "n1", System.currentTimeMillis()));
        assertEquals(ReplayErrorCode.REPLAY_STORE_UNAVAILABLE.getCode(), ex.getCode());
    }

    @Test
    void nonceStorageCannotFailOpen() {
        ReplayProperties properties = new ReplayProperties();
        properties.setFailOpen(true);
        NonceStore failing = (key, ttl) -> {
            throw new IllegalStateException("redis down");
        };
        DefaultReplayGuard guard = guard(properties, failing);
        assertThrows(BizException.class, () -> guard.check("crypto", "n1", System.currentTimeMillis()));
    }

    @Test
    void acquireKeepsNonceForCallerTtlAndRejectsStoreFailureEvenWhenFailOpen() {
        ReplayProperties properties = new ReplayProperties();
        properties.setFailOpen(true);
        InMemoryNonceStore store = new InMemoryNonceStore();
        DefaultReplayGuard guard = guard(properties, store);
        assertDoesNotThrow(() -> guard.acquire("crypto", "nonce-a", Duration.ofMinutes(10)));
        assertThrows(BizException.class, () -> guard.acquire("crypto", "nonce-a", Duration.ofMinutes(10)));
        NonceStore failing = (key, ttl) -> {
            throw new IllegalStateException("down");
        };
        BizException ex = assertThrows(BizException.class,
                () -> guard(properties, failing).acquire("crypto", "nonce-b", Duration.ofMinutes(10)));
        assertEquals(ReplayErrorCode.REPLAY_STORE_UNAVAILABLE.getCode(), ex.getCode());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "P3_FAULT_PORT", matches = "[0-9]+")
    void noEvictionWriteRejection() {
        var limited = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("P3_FAULT_PORT")));
        limited.afterPropertiesSet();
        try {
            var guard = guard(new ReplayProperties(), new RedisNonceStore(new StringRedisTemplate(limited)));
            assertThrows(BizException.class, () -> guard.acquire("crypto", UUID.randomUUID().toString(), Duration.ofMinutes(10)));
        } finally {
            limited.destroy();
        }
    }
}
