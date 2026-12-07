package com.ingot.cloud.auth.ledger;

import com.ingot.framework.commons.model.security.LedgerStorageMode;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>真实三节点GR验证物理事务屏障、REQUIRES_NEW隔离和嵌套回滚；不使用standalone门禁。</p>
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named = "LEDGER_GR_JDBC_URL", matches = ".+/ingot_gr_test.*")
class LedgerGroupReplicationIntegrationTest {
    private JdbcTemplate admin, jdbc;
    private String database;
    private DataSourceTransactionManager manager;
    private LedgerStorageGuard guard;
    private JdbcSecurityLedger ledger;

    @BeforeEach void database() {
        String url = System.getenv("LEDGER_GR_JDBC_URL"), user = System.getenv("LEDGER_GR_JDBC_USER"), password = System.getenv("LEDGER_GR_JDBC_PASSWORD");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        database = "ingot_gr_it_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE " + database);
        var source = new DriverManagerDataSource(url.replace("/ingot_gr_test", "/" + database), user, password);
        jdbc = new JdbcTemplate(source); manager = new DataSourceTransactionManager(source);
        new ResourceDatabasePopulator(new ClassPathResource("sql/auth-security-ledger/schema.sql")).execute(source);
        guard = spy(new LedgerStorageGuard(jdbc, LedgerStorageMode.GROUP_REPLICATION));
        byte[] encryption = new byte[32], index = new byte[32]; Arrays.fill(encryption, (byte) 1); Arrays.fill(index, (byte) 2);
        ledger = new JdbcSecurityLedger(jdbc, manager, guard, new LedgerCryptography("fixture", Map.of("fixture", Base64.getEncoder().encodeToString(encryption)),
                Base64.getEncoder().encodeToString(index)), "gr-ledger-fixture-0001");
        ledger.initializeEmpty(); ledger.promotePrepared(); clearInvocations(guard);
    }
    @AfterEach void cleanup() { if (admin != null && database != null) admin.execute("DROP DATABASE " + database); }
    @Test void nestedRequiredOperationsUseOneBarrierAndCommitAtomically() {
        ledger.transaction(tx -> {
            assertTrue(tx.insert(LedgerTable.SCOPE, entry("scope")));
            ledger.transaction(nested -> { assertTrue(nested.insert(LedgerTable.OPERATION, entry("operation"))); return null; });
            ledger.transaction(nested -> { assertTrue(nested.read(LedgerTable.SCOPE, "scope", false).isPresent()); return null; });
            return null;
        });
        verify(guard, times(1)).verify();
        ledger.transaction(tx -> { assertTrue(tx.read(LedgerTable.OPERATION, "operation", false).isPresent()); return null; });
        verify(guard, times(2)).verify();
    }
    @Test void newPhysicalTransactionMustCheckItsOwnBarrierAndOuterMarkerIsRestored() {
        var independent = new TransactionTemplate(manager); independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        ledger.transaction(tx -> {
            independent.execute(status -> ledger.transaction(inner -> null));
            ledger.transaction(inner -> null); return null;
        });
        verify(guard, times(2)).verify();
        ledger.transaction(tx -> null); verify(guard, times(3)).verify();
    }
    @Test void caughtNestedFailureStillRollsBackWholeRequiredTransaction() {
        assertThrows(DataAccessException.class, () -> ledger.transaction(tx -> {
            tx.insert(LedgerTable.SCOPE, entry("rolled-back"));
            try { ledger.transaction(inner -> { throw new IllegalArgumentException("fixture rollback"); }); }
            catch (IllegalArgumentException expected) { /* TransactionTemplate仍必须标记rollback-only。 */ }
            return null;
        }));
        ledger.transaction(tx -> { assertTrue(tx.read(LedgerTable.SCOPE, "rolled-back", false).isEmpty()); return null; });
    }
    private LedgerEntry entry(String id) { return new LedgerEntry(id, 0, null, "{}", Map.of()); }
}
