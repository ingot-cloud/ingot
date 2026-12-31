package com.ingot.cloud.auth.ledger;

import java.sql.SQLException;
import com.alibaba.druid.filter.FilterChain;
import com.alibaba.druid.pool.DruidDataSource;
import com.alibaba.druid.proxy.jdbc.ConnectionProxy;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuthJdbcMetricsTest {
    @Test void recordsRejectedBorrowAndCommitWithoutChangingCause() throws SQLException {
        var registry = new SimpleMeterRegistry();
        var filter = new AuthJdbcMetrics(registry);
        var chain = mock(FilterChain.class);
        var connection = mock(ConnectionProxy.class);
        var failure = new SQLException("synthetic");
        try (var pool = new DruidDataSource()) {
            when(chain.dataSource_connect(pool, 5000)).thenThrow(failure);
            assertSame(failure, assertThrows(SQLException.class, () -> filter.dataSource_getConnection(chain, pool, 5000)));
        }
        doThrow(failure).when(chain).connection_commit(connection);
        assertSame(failure, assertThrows(SQLException.class, () -> filter.connection_commit(chain, connection)));
        for (String stage : new String[]{"acquire", "commit"}) {
            assertEquals(1, registry.get("ingot.auth.jdbc.duration").tags("stage", stage, "outcome", "failure").timer().count());
        }
    }
}
