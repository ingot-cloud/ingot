package com.ingot.framework.cache.source;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证连续降级告警涵盖最近成功快照到本地地板的切换。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class CacheSourceHolderTest {
    @Test
    void fallbackEscalatesUntilRemoteRecovery() {
        var source = new CacheSourceHolder();
        var start = LocalDateTime.now(ZoneOffset.UTC).minusHours(25);
        source.markAt(CacheSource.REMOTE, start);
        assertEquals(1, source.loadVersion());
        source.markAt(CacheSource.LAST_KNOWN_GOOD, start.plusMinutes(1));
        source.mark(CacheSource.LOCAL_FLOOR);
        assertTrue(source.prolongedFallback());
        assertEquals(start, source.lastSuccessAt());
        assertEquals(start.plusMinutes(1), source.degradedSince());
        source.mark(CacheSource.REMOTE);
        assertFalse(source.prolongedFallback());
        assertNull(source.degradedSince());
        assertEquals(2, source.loadVersion());
    }
}
