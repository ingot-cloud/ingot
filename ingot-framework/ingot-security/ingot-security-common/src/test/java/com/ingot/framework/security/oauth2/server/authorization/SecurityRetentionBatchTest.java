package com.ingot.framework.security.oauth2.server.authorization;

import com.alibaba.druid.pool.DruidDataSource;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>回收作业为在线请求让出业务连接，不依赖其他池是否向全局注册指标。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class SecurityRetentionBatchTest {
    @EnableConfigurationProperties(SecurityRetentionProperties.class)
    static class RetentionBinding {}

    @Test void outboxBatchesKeepTheSingleBatchDefaultAndRejectExcessWorkAtStartup() {
        var runner = new ApplicationContextRunner().withUserConfiguration(RetentionBinding.class);
        runner.run(context -> {
            var settings = context.getBean(SecurityRetentionProperties.class);
            assertEquals(1, settings.getOutboxBatches());
            assertEquals(100, settings.getBatchSize());
            assertEquals(5000, settings.getBudgetMillis());
        });
        String key = "ingot.security.retention.outbox-batches=";
        for (int value : new int[]{1, 6, 10}) {
            runner.withPropertyValues(key + value).run(context ->
                    assertEquals(value, context.getBean(SecurityRetentionProperties.class).getOutboxBatches()));
        }
        for (var value : new String[]{"-1", "0", "11", "1.5", "true", "2147483647"}) {
            runner.withPropertyValues(key + value).run(context -> assertNotNull(context.getStartupFailure()));
        }
        for (var invalid : new String[]{"batch-size=101", "budget-millis=5001"}) {
            runner.withPropertyValues(key + "10", "ingot.security.retention." + invalid)
                    .run(context -> assertNotNull(context.getStartupFailure()));
        }
    }

    @Test void stalledRequiresThreeCompleteRoundsAndResetsAfterAnyProgressOrOnlyProtection() {
        var progress = new SecurityRetentionBatch.Progress("fixture");
        var blocked = new SecurityRetentionBatch("fixture");
        blocked.count("eligible");
        blocked.count("budget");
        for (int i = 0; i < 3; i++) progress.committed(blocked);
        assertFalse(progress.finish());
        progress.committed(blocked);
        assertFalse(progress.finish());
        progress.committed(blocked);
        assertTrue(progress.finish());
        var protectedOnly = new SecurityRetentionBatch("fixture");
        protectedOnly.count("protected");
        protectedOnly.count("proposed_CHAIN");
        progress.committed(protectedOnly);
        assertFalse(progress.finish());
        progress.committed(blocked);
        assertFalse(progress.finish());
        progress.committed(blocked);
        assertFalse(progress.finish());
        var success = new SecurityRetentionBatch("fixture");
        success.count("deleted");
        progress.committed(success);
        progress.committed(blocked);
        assertFalse(progress.finish());
        assertFalse(progress.finish());
    }

    @Test void druidWaiterOrLastOccupiedSlotStopsBatchBeforeScanning() {
        var jdbc = mock(JdbcTemplate.class);
        var pool = mock(DruidDataSource.class);
        when(jdbc.getDataSource()).thenReturn(pool);
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(1L);
        when(pool.getMaxActive()).thenReturn(4);
        when(pool.getActiveCount()).thenReturn(3);
        var settings = new SecurityRetentionProperties();
        var batch = new SecurityRetentionBatch("fixture");
        assertDoesNotThrow(() -> batch.check(jdbc, settings));
        when(pool.getNotEmptyWaitThreadCount()).thenReturn(1);
        assertThrows(IllegalStateException.class, () -> batch.check(jdbc, settings));
        when(pool.getNotEmptyWaitThreadCount()).thenReturn(0);
        when(pool.getActiveCount()).thenReturn(4);
        assertThrows(IllegalStateException.class, () -> batch.check(jdbc, settings));
    }

    @Test void hikariChecksOnlyAttachedPoolAndUnknownCapacityIsProtected() {
        var source = mock(HikariDataSource.class);
        var pool = mock(HikariPoolMXBean.class);
        assertTrue(SecurityRetentionBatch.saturated(source));
        when(source.getHikariPoolMXBean()).thenReturn(pool);
        when(source.getMaximumPoolSize()).thenReturn(5);
        assertFalse(SecurityRetentionBatch.saturated(source));
        when(pool.getThreadsAwaitingConnection()).thenReturn(1);
        assertTrue(SecurityRetentionBatch.saturated(source));
        assertTrue(SecurityRetentionBatch.saturated(mock(javax.sql.DataSource.class)));
    }
}
