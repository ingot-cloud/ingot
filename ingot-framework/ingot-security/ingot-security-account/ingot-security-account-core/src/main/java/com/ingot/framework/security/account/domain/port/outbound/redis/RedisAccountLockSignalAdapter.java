package com.ingot.framework.security.account.domain.port.outbound.redis;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.TimeUnit;

import com.ingot.framework.commons.constants.RedisKeyConstants;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.account.domain.config.AccountLockSignalProperties;
import com.ingot.framework.security.account.domain.model.AccountLockSignal;
import com.ingot.framework.security.account.domain.port.outbound.AccountLockSignalPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.util.StringUtils;

/**
 * <p>基于 {@link StringRedisTemplate} 的账号锁定信号适配器：双 Key 写入/删除，读写均 fail-open。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@RequiredArgsConstructor
public class RedisAccountLockSignalAdapter implements AccountLockSignalPort {

    private static final String PERMANENT_VALUE = "1";
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final StringRedisTemplate redisTemplate;
    private final AccountLockSignalProperties properties;

    @Override
    public void writeLocked(AccountLockSignal signal) {
        if (signal == null || signal.userId() == null || signal.userType() == null) {
            return;
        }
        try {
            String userType = signal.userType().getValue();
            String value = signal.lockedUntil() == null
                    ? PERMANENT_VALUE
                    : ISO.format(signal.lockedUntil());
            long ttlSeconds = resolveTtlSeconds(signal.lockedUntil());
            if (ttlSeconds <= 0) {
                log.warn("[AccountLockSignal] TTL 无效，跳过写入 userId={}", signal.userId());
                return;
            }
            String uidKey = RedisKeyConstants.AccountLock.uidKey(userType, signal.userId());
            redisTemplate.opsForValue().set(uidKey, value, ttlSeconds, TimeUnit.SECONDS);
            if (StringUtils.hasText(signal.username())) {
                String nameKey = RedisKeyConstants.AccountLock.nameKey(userType, signal.username());
                redisTemplate.opsForValue().set(nameKey, value, ttlSeconds, TimeUnit.SECONDS);
            }
        } catch (Exception ex) {
            log.warn("[AccountLockSignal] writeLocked fail-open userId={}: {}",
                    signal.userId(), ex.getClass().getSimpleName());
        }
    }

    @Override
    public void clearLocked(AccountLockSignal signal) {
        if (signal == null || signal.userId() == null || signal.userType() == null) {
            return;
        }
        try {
            String userType = signal.userType().getValue();
            redisTemplate.delete(RedisKeyConstants.AccountLock.uidKey(userType, signal.userId()));
            if (StringUtils.hasText(signal.username())) {
                redisTemplate.delete(RedisKeyConstants.AccountLock.nameKey(userType, signal.username()));
            }
        } catch (Exception ex) {
            log.warn("[AccountLockSignal] clearLocked fail-open userId={}: {}",
                    signal.userId(), ex.getClass().getSimpleName());
        }
    }

    @Override
    public void rename(UserTypeEnum userType, Long userId, String oldName, String newName) {
        if (userType == null || userId == null || !StringUtils.hasText(oldName) || oldName.equals(newName)) {
            return;
        }
        String type = userType.getValue();
        try {
            redisTemplate.delete(RedisKeyConstants.AccountLock.nameKey(type, oldName));
            if (StringUtils.hasText(newName)) {
                // COPY 保留 UID 信号的绝对截止时间。无该信号时仍由账号域判定。
                redisTemplate.copy(RedisKeyConstants.AccountLock.uidKey(type, userId),
                        RedisKeyConstants.AccountLock.nameKey(type, newName), true);
            }
        } catch (RuntimeException unavailable) {
            log.warn("[AccountLockSignal] rename failed, relying on account state");
        }
    }

    @Override
    public boolean isLockedByUserId(UserTypeEnum userType, Long userId) {
        if (userType == null || userId == null) {
            return false;
        }
        try {
            return isLocked(RedisKeyConstants.AccountLock.uidKey(userType.getValue(), userId));
        } catch (Exception ex) {
            log.warn("[AccountLockSignal] isLockedByUserId fail-open userId={}: {}",
                    userId, ex.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public boolean isLockedByUsername(UserTypeEnum userType, String username) {
        if (userType == null || !StringUtils.hasText(username)) {
            return false;
        }
        try {
            return isLocked(RedisKeyConstants.AccountLock.nameKey(userType.getValue(), username));
        } catch (Exception ex) {
            log.warn("[AccountLockSignal] isLockedByUsername fail-open exception={}", ex.getClass().getSimpleName());
            return false;
        }
    }

    private boolean isLocked(String key) {
        String value = redisTemplate.opsForValue().get(key);
        if (!StringUtils.hasText(value)) {
            return false;
        }
        return PERMANENT_VALUE.equals(value)
                || LocalDateTime.parse(value, ISO).isAfter(LocalDateTime.now(ZoneOffset.UTC));
    }

    private long resolveTtlSeconds(LocalDateTime lockedUntil) {
        if (lockedUntil == null) {
            int days = Math.max(properties.getPermanentLockTtlDays(), 1);
            return Duration.ofDays(days).getSeconds();
        }
        Duration remaining = Duration.between(LocalDateTime.now(ZoneOffset.UTC), lockedUntil);
        if (remaining.isNegative() || remaining.isZero()) {
            return 0;
        }
        // 秒 TTL 向上取整避免提前删除；读信号时仍按 UTC 截止时刻精确判断。
        return remaining.getSeconds() + (remaining.getNano() == 0 ? 0 : 1);
    }
}
