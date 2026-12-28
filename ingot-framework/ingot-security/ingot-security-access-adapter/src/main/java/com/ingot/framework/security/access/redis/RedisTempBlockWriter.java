package com.ingot.framework.security.access.redis;

import java.time.Duration;

import com.ingot.framework.commons.constants.RedisKeyConstants;
import com.ingot.framework.security.access.service.TempBlockWriter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * Redis 临时封禁写入器（与网关共用 key 前缀）。
 *
 * @author jy
 * @since 1.0.0
 */
@Slf4j
public class RedisTempBlockWriter implements TempBlockWriter {

    private final StringRedisTemplate redisTemplate;

    public RedisTempBlockWriter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    private static final RedisScript<Long> BLOCK = RedisScript.of(RedisKeyConstants.Gateway.TEMP_BLOCK_SCRIPT, Long.class);

    @Override
    public void block(String keyType, String keyValue, Duration ttl) {
        tryBlockFirst(keyType, keyValue, ttl);
    }

    @Override
    public boolean tryBlockFirst(String keyType, String keyValue, Duration ttl) {
        return apply(keyType, keyValue, ttl, "block");
    }

    private boolean apply(String type, String value, Duration ttl, String mode) {
        if (redisTemplate == null || type == null || value == null) {
            return false;
        }
        try {
            Long result = redisTemplate.execute(BLOCK, java.util.List.of(buildKey(type, value)),
                    Long.toString(Math.max(1, effective(ttl).toMillis())), "login-failure", mode);
            return Long.valueOf(1).equals(result);
        } catch (RuntimeException unavailable) {
            log.warn("[LoginFailure] temporary block unavailable, type={}", type);
            return false;
        }
    }

    @Override
    public boolean isBlocked(String keyType, String keyValue) {
        if (redisTemplate == null || keyType == null || keyValue == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(buildKey(keyType, keyValue)));
        } catch (Exception e) {
            log.warn("[LoginFailure] isBlocked failed keyType={}", keyType);
            return false;
        }
    }

    @Override
    public void refreshTtl(String keyType, String keyValue, Duration ttl) {
        apply(keyType, keyValue, ttl, "refresh");
    }

    private static Duration effective(Duration ttl) {
        return ttl == null || ttl.isZero() || ttl.isNegative()
                ? Duration.ofSeconds(60)
                : ttl;
    }

    private static String buildKey(String keyType, String keyValue) {
        return RedisKeyConstants.Gateway.tempBlockKey(keyType, keyValue);
    }
}
