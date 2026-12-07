package com.ingot.cloud.iam.infrastructure.security;

import com.ingot.framework.commons.model.security.LedgerStorageMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>可选真实单机MySQL守卫验证；仅执行会话设置和SELECT，不运行迁移、初始化或业务写入。</p>
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named = "STORAGE_GUARD_STANDALONE_JDBC_URL", matches = "jdbc:mysql://.+")
class StorageGuardReadOnlyMysqlTest {
    @Test void actualStandalonePassesAndExplicitGrFailsWithoutFallback() {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(System.getenv("STORAGE_GUARD_STANDALONE_JDBC_URL"),
                System.getenv("STORAGE_GUARD_JDBC_USER"), System.getenv("STORAGE_GUARD_JDBC_PASSWORD")));
        assertDoesNotThrow(new IamMutationStorageGuard(jdbc, LedgerStorageMode.STANDALONE)::verify);
        assertThrows(DataAccessException.class, new IamMutationStorageGuard(jdbc, LedgerStorageMode.GROUP_REPLICATION)::verify);
        assertDoesNotThrow(new IamMutationStorageGuard(jdbc, LedgerStorageMode.STANDALONE)::verify);
    }
}
