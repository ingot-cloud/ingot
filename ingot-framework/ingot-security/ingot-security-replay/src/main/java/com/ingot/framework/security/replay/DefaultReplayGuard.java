package com.ingot.framework.security.replay;

import java.time.Duration;

import cn.hutool.core.util.StrUtil;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.security.replay.store.NonceStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <p>{@link ReplayGuard} 的默认实现。</p>
 *
 * <p>校验顺序：① 时间戳是否在允许窗口内；② nonce 是否首次出现（原子占用）。
 * 未启用时直接放行，无法确认 nonce 唯一性时拒绝执行。</p>
 *
 * @author jy
 * @since 1.0.0
 * @implNote nonce 判重委托 {@link NonceStore}，键由 {@code keyPrefix + namespace + nonce} 组成，时间戳模式下 TTL 至少覆盖去重窗口和允许的剩余时长。
 */
@Slf4j
@RequiredArgsConstructor
public class DefaultReplayGuard implements ReplayGuard {
    private final ReplayProperties properties;
    private final NonceStore nonceStore;

    @Override
    public void check(String namespace, String nonce, long timestamp) {
        if (!properties.isEnabled()) {
            return;
        }
        if (StrUtil.isBlank(nonce)) {
            throw new BizException(ReplayErrorCode.REPLAY_NONCE_DUPLICATE);
        }

        long now = System.currentTimeMillis();
        long skewMs = properties.getClockSkew().toMillis();
        if (timestamp < now - skewMs || timestamp > now + skewMs) {
            log.warn("[ingot-replay] 时间戳超窗 - namespace={}, ts={}, now={}, skewMs={}",
                    namespace, timestamp, now, skewMs);
            throw new BizException(ReplayErrorCode.REPLAY_TIMESTAMP_EXPIRED);
        }

        Duration window = properties.getWindow();
        if (window == null || window.toMillis() < 1) {
            throw new BizException(ReplayErrorCode.REPLAY_STORE_UNAVAILABLE);
        }
        // 允许时钟快于服务端。去重记录至少覆盖该时间戳仍会被接受的最后一毫秒。
        long remaining = Math.addExact(Math.addExact(timestamp - now, skewMs), 1L);
        reserve(buildKey(namespace, nonce), Duration.ofMillis(Math.max(window.toMillis(), remaining)), namespace);
    }

    @Override
    public void acquire(String namespace, String nonce, Duration ttl) {
        if (StrUtil.isBlank(nonce)) {
            throw new BizException(ReplayErrorCode.REPLAY_NONCE_DUPLICATE);
        }
        reserve(buildKey(namespace, nonce), ttl, namespace);
    }

    private void reserve(String key, Duration ttl, String namespace) {
        if (ttl == null || ttl.toMillis() < 1) {
            throw new BizException(ReplayErrorCode.REPLAY_STORE_UNAVAILABLE);
        }
        boolean acquired;
        try {
            acquired = nonceStore.tryAcquire(key, ttl);
        } catch (Exception e) {
            log.error("[ingot-replay] 存储不可用，拒绝占用 - namespace={}", namespace);
            throw new BizException(ReplayErrorCode.REPLAY_STORE_UNAVAILABLE);
        }
        if (!acquired) {
            throw new BizException(ReplayErrorCode.REPLAY_NONCE_DUPLICATE);
        }
    }

    private String buildKey(String namespace, String nonce) {
        return properties.getKeyPrefix() + namespace + ":" + nonce;
    }
}
