package com.ingot.cloud.gateway.security;

import com.ingot.framework.commons.constants.RedisKeyConstants;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * PassToken 存储与消费。
 *
 * <p>Key: {@link RedisKeyConstants.Gateway#PASS_TOKEN_PREFIX}{@code {scope}:{token}}，value：剩余可消费次数（整数）。
 * 签发 = SET key remaining EX ttl；消费 = DECR + 当 &lt;=0 时删除（Lua 原子）。</p>
 *
 * @author jy
 * @since 2026/5/26
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PassTokenStore {

    private static final RedisScript<Long> CONSUME_SCRIPT = RedisScript.of(
            "if redis.call('PTTL',KEYS[1]) <= 0 then return -1 end\n" +
            "local v = redis.call('DECR', KEYS[1])\n" +
                    "if v <= 0 then redis.call('DEL', KEYS[1]) end\n" +
                    "return v", Long.class);

    private final ObjectProvider<ReactiveStringRedisTemplate> redisProvider;
    private ReactiveStringRedisTemplate redisTemplate;

    @PostConstruct
    void init() {
        redisTemplate = redisProvider.getIfAvailable();
        if (redisTemplate == null) {
            log.info("[PassTokenStore] reactive redis not available, PassToken disabled");
        }
    }

    public Mono<String> issue(String scope, int ttlSec, int remaining) {
        if (redisTemplate == null) {
            return Mono.empty();
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        String key = buildKey(scope, token);
        return redisTemplate.opsForValue()
                .set(key, String.valueOf(Math.max(GatewaySecurityConstants.MIN_PASS_TOKEN_REMAINING, remaining)),
                        Duration.ofSeconds(Math.max(GatewaySecurityConstants.MIN_PASS_TOKEN_REMAINING, ttlSec)))
                .filter(Boolean.TRUE::equals).map(saved -> token);
    }

    /**
     * 消费一次：成功返回 true（包括剩余次数减 1 的情况）；token 不存在返回 false。
     */
    public Mono<Boolean> consume(String scope, String token) {
        if (redisTemplate == null || token == null) {
            return Mono.just(false);
        }
        String key = buildKey(scope, token);
        List<String> keys = Collections.singletonList(key);
        return redisTemplate.execute(CONSUME_SCRIPT, keys, Collections.emptyList())
                .next()
                .map(v -> v >= 0).defaultIfEmpty(false)
                .onErrorResume(e -> {
                    log.warn("[PassTokenStore] consume failed", e);
                    return Mono.just(false);
                });
    }

    private static String buildKey(String scope, String token) {
        String effectiveScope = scope == null ? GatewaySecurityConstants.DEFAULT_PASS_TOKEN_SCOPE : scope;
        return RedisKeyConstants.Gateway.passTokenKey(effectiveScope, token);
    }
}
