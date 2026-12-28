package com.ingot.cloud.gateway.security;

import java.time.Duration;

import com.ingot.framework.commons.constants.RedisKeyConstants;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * 基于 Redis 的短期临时封禁存储。
 *
 * <p>当限流违规次数在滑动窗口内达到
 * {@link com.ingot.framework.gateway.rule.client.violation.model.ViolationEscalationConfig#getBlockThreshold()} 时，
 * {@link SentinelBlockHandler} 调用 {@link #block} 写入临时封禁；{@link BlacklistFilter} 在静态名单
 * 未命中时通过 {@link #isBlocked} 读取并返回 403。</p>
 *
 * <h3>Key 规范</h3>
 * <p>{@link RedisKeyConstants.Gateway#TEMP_BLOCK_PREFIX}{@code {keyType}:{keyValue}}，
 * value 为触发的规则编码（如 {@link GatewaySecurityConstants#RULE_CODE_RATE_LIMIT}），
 * TTL 由 {@link com.ingot.framework.gateway.rule.client.violation.model.ViolationEscalationConfig#getTempBlockTtlSec()} 决定。</p>
 *
 * <h3>相关配置</h3>
 * <pre>{@code
 * ingot:
 *   security:
 *     violation-escalation:
 *       enabled: true
 *       policy:
 *         temp-block-ttl-sec: 900
 *     blacklist:
 *       enabled: true          # BlacklistFilter 才会查询本 Store
 * spring:
 *   data:
 *     redis:
 *       host: localhost        # 未配置时本类静默降级，临时封禁不可用
 * }</pre>
 *
 * <p>{@link ReactiveStringRedisTemplate} 不可用时，所有方法返回 {@code false} / {@code empty()}，
 * 主链路不受影响。</p>
 *
 * @author jy
 * @since 2026/5/26
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TempBlockStore {

    private final ObjectProvider<ReactiveStringRedisTemplate> redisProvider;
    private ReactiveStringRedisTemplate redisTemplate;

    @PostConstruct
    void init() {
        redisTemplate = redisProvider.getIfAvailable();
        if (redisTemplate == null) {
            log.info("[TempBlockStore] ReactiveStringRedisTemplate not available, temp-block disabled");
        }
    }

    public Mono<Boolean> isBlocked(String keyType, String keyValue) {
        if (redisTemplate == null || keyValue == null) {
            return Mono.just(false);
        }
        return redisTemplate.hasKey(buildKey(keyType, keyValue));
    }

    private static final RedisScript<Long> BLOCK = RedisScript.of(RedisKeyConstants.Gateway.TEMP_BLOCK_SCRIPT, Long.class);

    public Mono<Boolean> block(String keyType, String keyValue, String ruleCode, Duration ttl) {
        return apply(keyType, keyValue, ruleCode, ttl, "block").map(value -> value >= 0);
    }

    /** 返回首次写入边沿。已有封禁仅延长至较晚截止。 */
    public Mono<Boolean> tryBlockFirst(String keyType, String keyValue, String ruleCode, Duration ttl) {
        return apply(keyType, keyValue, ruleCode, ttl, "block").map(value -> value == 1);
    }

    /** 仅延长已有封禁，未命中或原期限较晚时返回 false。 */
    public Mono<Boolean> refreshTtl(String keyType, String keyValue, Duration ttl) {
        return apply(keyType, keyValue, "", ttl, "refresh").map(value -> value == 2);
    }

    private Mono<Long> apply(String type, String value, String rule, Duration ttl, String mode) {
        if (redisTemplate == null || value == null || ttl == null || ttl.isNegative() || ttl.isZero())
            return Mono.just(-1L);
        return redisTemplate.execute(BLOCK, java.util.List.of(buildKey(type, value)),
                        java.util.List.of(Long.toString(Math.max(1, ttl.toMillis())), rule == null ? "" : rule, mode))
                .next().defaultIfEmpty(-1L).onErrorResume(error -> {
                    log.warn("[TempBlock] store unavailable");
                    return Mono.just(-1L);
                });
    }

    public Mono<Long> unblock(String keyType, String keyValue) {
        if (redisTemplate == null || keyValue == null) {
            return Mono.just(0L);
        }
        return redisTemplate.delete(buildKey(keyType, keyValue));
    }

    private static String buildKey(String keyType, String keyValue) {
        return RedisKeyConstants.Gateway.tempBlockKey(keyType, keyValue);
    }
}
