package com.ingot.framework.vc.module.captcha;

import java.util.List;
import java.util.concurrent.TimeUnit;

import com.anji.captcha.service.CaptchaCacheService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * <p>Description  : IngotCaptchaCacheService.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2023/6/25.</p>
 * <p>Time         : 2:57 PM.</p>
 */
public class InCaptchaCacheService implements CaptchaCacheService {
    private static final String REDIS = "redis";
    private static final RedisScript<String> TAKE = RedisScript.of("""
            if redis.call('PTTL', KEYS[1]) <= 0 then return nil end
            return redis.call('GETDEL', KEYS[1])
            """, String.class);

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public void set(String key, String value, long expiresInSeconds) {
        if (expiresInSeconds <= 0) {
            throw new IllegalArgumentException("Invalid captcha lifetime");
        }
        stringRedisTemplate.opsForValue().set(key, value, expiresInSeconds, TimeUnit.SECONDS);
    }

    /** AJ 的二次核验只调用 exists 再 delete，在 exists 时完成唯一消费。 */
    @Override
    public boolean exists(String key) {
        // AJ 1.3 的二次验证只调用 exists/delete，一次校验调用 exists/get/delete。
        if (key.startsWith("RUNNING:CAPTCHA:second-")) {
            return stringRedisTemplate.execute(TAKE, List.of(key)) != null;
        }
        return Boolean.TRUE.equals(stringRedisTemplate.hasKey(key));
    }

    @Override
    public void delete(String key) {
        stringRedisTemplate.delete(key);
    }

    /** 首次挑战在读取时取走，其他用途的缓存读保持原语义。 */
    @Override
    public String get(String key) {
        if (key.startsWith("RUNNING:CAPTCHA:")) {
            return stringRedisTemplate.execute(TAKE, List.of(key));
        }
        return stringRedisTemplate.opsForValue().get(key);
    }

    @Override
    public String type() {
        return REDIS;
    }
}
