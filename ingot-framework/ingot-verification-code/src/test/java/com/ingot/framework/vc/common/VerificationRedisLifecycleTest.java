package com.ingot.framework.vc.common;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import com.ingot.framework.data.redis.config.InRedisTemplateConfiguration;
import com.ingot.framework.vc.module.captcha.DefaultCaptchaVCPreChecker;
import com.ingot.framework.vc.module.captcha.InCaptchaCacheService;
import com.ingot.framework.vc.module.email.DefaultEmailVCPreChecker;
import com.ingot.framework.vc.module.sms.DefaultSmsVCPreChecker;
import com.ingot.framework.vc.properties.EmailCodeProperties;
import com.ingot.framework.vc.properties.ImageCodeProperties;
import com.ingot.framework.vc.properties.SMSCodeProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>使用独立 Redis 校验真实序列化、原子占用和过期边界。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named = "P3_REDIS_PORT", matches = "[0-9]+")
class VerificationRedisLifecycleTest {
    private final String id = UUID.randomUUID().toString();
    private LettuceConnectionFactory factory;
    private RedisTemplate<String, Object> redis;

    @BeforeEach
    void connect() {
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("P3_REDIS_PORT")));
        factory.afterPropertiesSet();
        redis = new InRedisTemplateConfiguration().redisTemplate(factory);
    }

    @AfterEach
    void close() {
        factory.destroy();
    }

    @Test
    void oneWinnerPerCodeAndWrongAnswerDoesNotRenew() {
        var repository = new DefaultVCRepository(redis);
        for (VCType type : List.of(VCType.SMS, VCType.EMAIL)) {
            int ttl = type == VCType.SMS ? new SMSCodeProperties().getExpireIn() : new EmailCodeProperties().getExpireIn();
            String key = VCConstants.getRepositoryKey(id, type);
            repository.save(id, VC.instance(type, "123456", ttl));
            long initial = remaining(key);
            assertTrue(initial > ttl * 1000L - 5000 && initial <= ttl * 1000L);
            assertThrows(VCException.class, () -> repository.consume(id, type, "incorrect"));
            assertTrue(remaining(key) <= initial);
            assertEquals(1, winners(() -> repository.consume(id, type, "123456")));
            assertEquals(-2, remaining(key));
            assertThrows(IllegalArgumentException.class, () -> repository.save(id, VC.instance(type, "code", 0)));
        }
    }

    @Test
    void sendAndCheckAreAtomicAndOnlyDailyCountsSlide() {
        var sms = new SMSCodeProperties();
        sms.setOpsLimitCheckPerMinute(3);
        sms.setIpPhoneLimitCountOfDay(2);
        sms.setPhoneLimitCountOfDay(2);
        sms.setIpLimitCountOfDay(2);
        var checker = new DefaultSmsVCPreChecker(redis, sms);
        assertEquals(1, winners(() -> checker.beforeSend(id, id)));
        String interval = VCConstants.getSmsCheckKey(id, id, "rate");
        assertTrue(remaining(interval) > 55000 && remaining(interval) <= 60000);
        for (String dimension : List.of("ipPhoneCount", "phoneCount", "ipCount")) {
            String key = VCConstants.getSmsCheckKey(id, id, dimension);
            assertEquals(1, redis.opsForValue().get(key));
            assertTrue(remaining(key) > 86395000 && remaining(key) <= 86400000);
            redis.expire(key, Duration.ofSeconds(10));
        }
        redis.delete(interval);
        checker.beforeSend(id, id);
        String daily = VCConstants.getSmsCheckKey(id, id, "phoneCount");
        assertEquals(2, redis.opsForValue().get(daily));
        assertTrue(remaining(daily) > 86395000);
        redis.delete(interval);
        assertThrows(VCException.class, () -> checker.beforeSend(id, id));
        assertFalse(redis.hasKey(interval));
        String check = VCConstants.getSmsCheckKey("check", id, "check");
        checker.beforeCheck(id);
        redis.expire(check, Duration.ofSeconds(10));
        assertEquals(2, winners(() -> checker.beforeCheck(id)));
        assertTrue(remaining(check) > 0 && remaining(check) <= 10000);
        String total = "vc_details:sms:count:" + id;
        String rate = "vc_details:sms:rate:" + id;
        VCQuota.send(redis, List.of(rate, total), List.of("vc.check.sms.rate", "vc.check.sms.total"), 60, 1);
        assertTrue(remaining(total) > 86395000);
        redis.delete(rate);
        assertThrows(VCException.class, () -> VCQuota.send(redis, List.of(rate, total),
                List.of("vc.check.sms.rate", "vc.check.sms.total"), 60, 1));
        assertFalse(redis.hasKey(rate));
        var email = new DefaultEmailVCPreChecker(redis, new EmailCodeProperties());
        assertEquals(1, winners(() -> email.beforeSend(id, id)));
        assertTrue(remaining(VCConstants.getEmailCheckKey(id, id)) > 0);
    }

    @Test
    void graphicalAndSecondaryProofCanOnlyBeTakenOnce() {
        var limits = new ImageCodeProperties();
        limits.setOpsLimitGetPerMinute(3);
        limits.setOpsLimitCheckPerMinute(2);
        var guard = new DefaultCaptchaVCPreChecker(redis, limits);
        assertEquals(3, winners(() -> guard.beforeSend(id, id)));
        assertEquals(2, winners(() -> guard.beforeCheck(id)));
        assertTrue(remaining(VCConstants.getCaptchaCheckKey("check", id)) > 55000);
        var cache = new InCaptchaCacheService();
        ReflectionTestUtils.setField(cache, "stringRedisTemplate", new StringRedisTemplate(factory));
        String challenge = "RUNNING:CAPTCHA:" + id;
        String proof = "RUNNING:CAPTCHA:second-" + id;
        assertThrows(IllegalArgumentException.class, () -> cache.set(challenge, "test", 0));
        cache.set(challenge, "test", 30);
        assertTrue(remaining(challenge) > 0 && remaining(challenge) <= 30000);
        assertEquals(1, IntStream.range(0, 16).parallel().filter(i -> cache.get(challenge) != null).count());
        cache.set(proof, "proof", 30);
        assertEquals(1, IntStream.range(0, 16).parallel().filter(i -> cache.exists(proof)).count());
    }

    private long winners(Runnable attempt) {
        return IntStream.range(0, 16).parallel().filter(i -> {
            try {
                attempt.run();
                return true;
            } catch (VCException rejected) {
                return false;
            }
        }).count();
    }

    private long remaining(String key) {
        return redis.getExpire(key, TimeUnit.MILLISECONDS);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "P3_FAULT_PORT", matches = "[0-9]+")
    void noEvictionWriteRejection() {
        var limited = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("P3_FAULT_PORT")));
        limited.afterPropertiesSet();
        try {
            var blocked = new InRedisTemplateConfiguration().redisTemplate(limited);
            var checker = new DefaultEmailVCPreChecker(blocked, new EmailCodeProperties());
            assertThrows(org.springframework.dao.DataAccessException.class, () -> checker.beforeSend(id, id));
            var repository = new DefaultVCRepository(blocked);
            assertThrows(org.springframework.dao.DataAccessException.class,
                    () -> repository.save(id, VC.instance(VCType.EMAIL, "123456", 600)));
        } finally {
            limited.destroy();
        }
    }
}
