package com.ingot.cloud.auth.ledger;

import java.sql.SQLException;
import com.alibaba.druid.pool.GetConnectionTimeoutException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** 在原池上验证事务绑定、超时和语句失败的计时边界。 */
class AuthJdbcMetricsIntegrationTest extends LedgerMysqlFixture {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test void oneTransactionUsesOneConnectionAndTimesPhysicalOperations() {
        try (var pool = pool(1)) {
            pool.getProxyFilters().add(new AuthJdbcMetrics(registry));
            var db = store(INCARNATION, true, false, pool);
            db.transaction(tx -> tx.transaction(inner -> inner.now()));
            assertEquals(1, count("acquire", "success"));
            assertEquals(1, count("hold", "success"));
            assertEquals(1, count("commit", "success"));
            // 设置 UTC、核验存储和控制行、查数据库时钟。
            assertEquals(4, count("execute", "success"));
            assertEquals(0, pool.getActiveCount());
            assertTrue(registry.getMeters().stream().allMatch(m -> m.getId().getTags().size() == 2));
        }
    }

    @Test void timeoutAndFailedSqlKeepOriginalExceptionsAndReleaseThePool() throws Exception {
        try (var pool = pool(1)) {
            pool.setMaxWait(100);
            pool.getProxyFilters().add(new AuthJdbcMetrics(registry));
            try (var held = pool.getConnection()) {
                assertThrows(GetConnectionTimeoutException.class, pool::getConnection);
                assertEquals(1, count("acquire", "timeout"));
                assertEquals(0, count("acquire", "failure"));
                assertEquals(0, count("hold", "success"));
                try (var statement = held.createStatement()) {
                    assertThrows(SQLException.class, () -> statement.execute("SELECT * FROM missing_probe_table"));
                    assertEquals(1, count("execute", "failure"));
                }
            }
            assertEquals(1, new JdbcTemplate(pool).queryForObject("SELECT 1", Integer.class));
            assertEquals(2, count("hold", "success"));
            assertEquals(1, count("execute", "success"));
            assertEquals(0, pool.getActiveCount());
        }
    }

    private long count(String stage, String outcome) {
        return registry.get("ingot.auth.jdbc.duration").tags("stage", stage, "outcome", outcome).timer().count();
    }
}
