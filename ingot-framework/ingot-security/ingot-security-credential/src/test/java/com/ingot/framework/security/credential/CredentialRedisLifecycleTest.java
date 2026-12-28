package com.ingot.framework.security.credential;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.security.api.model.vo.CredentialPolicyConfigVO;
import com.ingot.framework.cache.source.CacheSource;
import com.ingot.framework.cache.source.CacheSourceHolder;
import com.ingot.framework.security.credential.config.CredentialCacheProperties;
import com.ingot.framework.security.credential.config.CredentialSecurityAutoConfiguration;
import com.ingot.framework.security.credential.config.CredentialSecurityProperties;
import com.ingot.framework.security.credential.internal.CredentialRemoteUnavailableException;
import com.ingot.framework.security.credential.internal.LocalFloorSupplier;
import com.ingot.framework.security.credential.internal.RemoteCredentialPolicyConfigService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>使用专用测试实例校验凭证策略热缓存与兜底快照的边界。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named = "P3_REDIS_PORT", matches = "[0-9]+")
class CredentialRedisLifecycleTest {
    @Test
    void unsafePolicyIsNeverCachedOrRestoredAndRecoveryUpdatesLkg() throws Exception {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("P3_REDIS_PORT")));
        factory.afterPropertiesSet();
        var redis = new StringRedisTemplate(factory);
        String hot = "in:credential:configs:all";
        String lkg = "in:credential:policy:lkg";
        boolean isolated = false;
        try {
            assertFalse(redis.hasKey(hot));
            assertFalse(redis.hasKey(lkg));
            isolated = true;
            var mapper = new ObjectMapper();
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("redis", redis);
            beans.registerSingleton("mapper", mapper);
            var source = new CacheSourceHolder();
            var props = new CredentialSecurityProperties();
            var settings = new CredentialCacheProperties();
            settings.setL1Enabled(false);
            var remote = mock(RemoteCredentialPolicyConfigService.class);
            var cache = new CredentialSecurityAutoConfiguration().credentialPolicyConfigCache(
                    remote, new LocalFloorSupplier(props), source, settings, props,
                    beans.getBeanProvider(StringRedisTemplate.class), beans.getBeanProvider(ObjectMapper.class),
                    beans.getBeanProvider(com.ingot.framework.cache.registry.LayeredCacheRegistry.class));

            var sensitive = new CredentialPolicyConfigVO();
            sensitive.setPolicyType("4");
            sensitive.setPriority(10);
            sensitive.setPolicyConfig(Map.of("fixedPassword", "test-fixture"));
            var reusable = new CredentialPolicyConfigVO();
            reusable.setPolicyType("4");
            reusable.setPriority(10);
            reusable.setPolicyConfig(Map.of("apiKey", "test-fixture"));
            var safe = new CredentialPolicyConfigVO();
            safe.setPolicyType("1");
            safe.setPriority(10);
            safe.setPolicyConfig(Map.of("minLength", 13));
            var malformed = new CredentialPolicyConfigVO();
            malformed.setPolicyType("2");
            malformed.setPriority(10);
            malformed.setPolicyConfig(Map.of("checkCount", "1.5"));
            when(remote.getAll()).thenReturn(List.of(sensitive)).thenReturn(List.of(reusable))
                    .thenThrow(new CredentialRemoteUnavailableException("unavailable"))
                    .thenReturn(List.of(safe)).thenReturn(List.of(malformed)).thenThrow(new CredentialRemoteUnavailableException("unavailable"))
                    .thenReturn(List.of()).thenThrow(new CredentialRemoteUnavailableException("unavailable"))
                    .thenReturn(List.of(safe));
            assertEquals(List.of(sensitive), cache.get("all"));
            assertEquals(List.of(reusable), cache.get("all"));
            assertFalse(redis.hasKey(hot));
            assertFalse(redis.hasKey(lkg));
            String unsafe = mapper.writeValueAsString(List.of(sensitive));
            redis.opsForValue().set(lkg, unsafe);
            redis.opsForValue().set(hot, unsafe, Duration.ofMinutes(1));
            assertFalse(cache.get("all").contains(sensitive));
            assertEquals(CacheSource.LOCAL_FLOOR, source.current());
            cache.evictAll();
            assertEquals(List.of(safe), cache.get("all"));
            assertEquals(-1, redis.getExpire(lkg));
            assertTrue(redis.getExpire(hot) > 1790 && redis.getExpire(hot) <= 1800);
            redis.expire(hot, Duration.ofSeconds(10));
            assertEquals(List.of(safe), cache.get("all"));
            assertTrue(redis.getExpire(hot) <= 10);
            cache.evictAll();
            String snapshot = redis.opsForValue().get(lkg);
            assertEquals(List.of(malformed), cache.get("all"));
            assertFalse(redis.hasKey(hot));
            assertEquals(snapshot, redis.opsForValue().get(lkg));
            assertEquals(List.of(safe), cache.get("all"));
            assertEquals(CacheSource.LAST_KNOWN_GOOD, source.current());
            cache.evictAll();
            assertTrue(cache.get("all").isEmpty());
            assertEquals("[]", redis.opsForValue().get(lkg));
            assertFalse(redis.hasKey(hot));
            assertTrue(cache.get("all").isEmpty());
            assertEquals(CacheSource.LAST_KNOWN_GOOD, source.current());
            assertEquals(List.of(safe), cache.get("all"));
            assertEquals(CacheSource.REMOTE, source.current());
            assertNotNull(source.lastSuccessAt());
            assertNull(source.degradedSince());
            assertEquals(6, source.loadVersion());
        } finally {
            try {
                if (isolated) redis.delete(List.of(hot, lkg));
            } finally {
                factory.destroy();
            }
        }
    }
}
