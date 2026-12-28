package com.ingot.framework.cache.source;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * <p>当前缓存来源与累计降级次数的进程内持有者，供日志与 Actuator 端点观测降级态。</p>
 *
 * <p>仅由 {@code ResilientCacheLayer} 在每次真实加载后更新；L1/L2 命中不改变来源，
 * 因此该值反映的是「最近一次穿透到底层时数据从哪来」。线程安全。</p>
 *
 * @author jy
 * @since 1.0.0
 * @see CacheSource
 */
public class CacheSourceHolder {

    private final AtomicReference<CacheSource> current = new AtomicReference<>(CacheSource.REMOTE);
    private final AtomicLong lastKnownGoodCount = new AtomicLong();
    private final AtomicLong localFloorCount = new AtomicLong();
    private final AtomicReference<LocalDateTime> lastDegradeAt = new AtomicReference<>();

    private final AtomicLong loadVersion = new AtomicLong();
    private volatile LocalDateTime lastSuccessAt;
    private volatile LocalDateTime degradedSince;

    /** 记录本进程的成功加载版本，热命中不伪造远端成功。 */
    public void mark(CacheSource source) {
        markAt(source, LocalDateTime.now(ZoneOffset.UTC));
    }

    synchronized void markAt(CacheSource source, LocalDateTime now) {
        current.set(source);
        if (source == CacheSource.REMOTE) {
            loadVersion.incrementAndGet();
            lastSuccessAt = now;
            degradedSince = null;
            return;
        }
        if (degradedSince == null) {
            degradedSince = now;
        }
        lastDegradeAt.set(now);
        if (source == CacheSource.LAST_KNOWN_GOOD) {
            lastKnownGoodCount.incrementAndGet();
        } else {
            localFloorCount.incrementAndGet();
        }
    }

    /** 本节点成功加载次数，重启归零，热命中不递增。 */
    public long loadVersion() {
        return loadVersion.get();
    }

    /** 最后一次成功加载的 UTC 时间，未加载过时为空。 */
    public LocalDateTime lastSuccessAt() {
        return lastSuccessAt;
    }

    /** 连续降级开始的 UTC 时间，恢复后清空。 */
    public LocalDateTime degradedSince() {
        return degradedSince;
    }

    /** 降级连续满 24 小时后升级告警。 */
    public boolean prolongedFallback() {
        LocalDateTime since = degradedSince;
        return since != null && !since.plusHours(24).isAfter(LocalDateTime.now(ZoneOffset.UTC));
    }

    public CacheSource current() {
        return current.get();
    }

    public long lastKnownGoodCount() {
        return lastKnownGoodCount.get();
    }

    public long localFloorCount() {
        return localFloorCount.get();
    }

    public LocalDateTime lastDegradeAt() {
        return lastDegradeAt.get();
    }
}
