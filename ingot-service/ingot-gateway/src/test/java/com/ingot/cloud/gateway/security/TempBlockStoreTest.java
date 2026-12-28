package com.ingot.cloud.gateway.security;

import java.time.Duration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link TempBlockStore#tryBlockFirst} 边沿语义单元测试。
 *
 * @author jy
 * @since 1.0.0
 */
class TempBlockStoreTest {

    private final ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
    private TempBlockStore store;

    @BeforeEach
    void setUp() {
        ObjectProvider<ReactiveStringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(redis);
        store = new TempBlockStore(provider);
        ReflectionTestUtils.setField(store, "redisTemplate", redis);
    }

    @Test
    void tryBlockFirst_firstTrue_secondFalse() {
        when(redis.execute(org.mockito.ArgumentMatchers.<org.springframework.data.redis.core.script.RedisScript<Long>>any(),
                any(java.util.List.class), any(java.util.List.class)))
                .thenReturn(reactor.core.publisher.Flux.just(1L), reactor.core.publisher.Flux.just(0L),
                        reactor.core.publisher.Flux.just(2L));
        assertTrue(store.tryBlockFirst("IP", "fixture", "RATE_LIMIT", Duration.ofSeconds(60)).block());
        assertFalse(store.tryBlockFirst("IP", "fixture", "RATE_LIMIT", Duration.ofSeconds(60)).block());
        assertTrue(store.refreshTtl("IP", "fixture", Duration.ofSeconds(90)).block());
    }
}
