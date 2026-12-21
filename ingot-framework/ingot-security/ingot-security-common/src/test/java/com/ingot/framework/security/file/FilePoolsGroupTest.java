package com.ingot.framework.security.file;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FilePoolsGroupTest {
    @Test
    void groupSelectionBelongsToPhysicalConnectionInitialization() {
        try (var pool = new HikariDataSource()) {
            FilePools.configureGroup(pool, false);
            assertEquals("SET SESSION innodb_lock_wait_timeout=1, SESSION max_execution_time=1000",
                    pool.getConnectionInitSql());
            pool.setJdbcUrl("jdbc:mysql://test/db?sessionVariables=x");
            assertThrows(IllegalArgumentException.class, () -> FilePools.configureGroup(pool, true));
            pool.setJdbcUrl("jdbc:mysql://test/db");
            FilePools.configureGroup(pool, true);
            assertEquals("innodb_lock_wait_timeout=1,max_execution_time=1000",
                    pool.getDataSourceProperties().getProperty("sessionVariables"));
            assertEquals("SET RESOURCE GROUP FC3_F", pool.getConnectionInitSql());
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FC1_TEST_MYSQL_GROUP", matches = "[0-9]+")
    void newPhysicalConnectionsKeepFileLimitsAndResourceGroup() throws Exception {
        try (var pool = new HikariDataSource()) {
            pool.setJdbcUrl("jdbc:mysql://127.0.0.1:" + System.getenv("FC1_TEST_MYSQL_GROUP")
                    + "/fc1?allowPublicKeyRetrieval=true&useSSL=false");
            pool.setUsername("root");
            pool.setPassword(System.getenv("FC1_TEST_PASSWORD"));
            pool.setMinimumIdle(0);
            pool.setMaximumPoolSize(1);
            FilePools.configureGroup(pool, true);
            long first = verifySession(pool);
            pool.getHikariPoolMXBean().softEvictConnections();
            assertNotEquals(first, verifySession(pool));
        }
    }

    private long verifySession(HikariDataSource pool) throws java.sql.SQLException {
        try (var connection = pool.getConnection(); var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT processlist_id, resource_group, "
                     + "@@innodb_lock_wait_timeout, @@max_execution_time "
                     + "FROM performance_schema.threads WHERE processlist_id = CONNECTION_ID()")) {
            assertTrue(result.next());
            assertEquals("FC3_F", result.getString(2));
            assertEquals(1, result.getInt(3));
            assertEquals(1000, result.getInt(4));
            return result.getLong(1);
        }
    }
}
