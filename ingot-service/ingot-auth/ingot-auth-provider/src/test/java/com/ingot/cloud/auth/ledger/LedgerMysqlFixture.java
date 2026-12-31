package com.ingot.cloud.auth.ledger;

import com.ingot.framework.commons.model.security.LedgerStorageMode;
import com.alibaba.druid.pool.DruidDataSource;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * <p>每项集成用例只拥有自己的随机MySQL库，不复用或修改业务数据。</p>
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named = "LEDGER_TEST_JDBC_URL", matches = ".+/ingot_ledger_test.*")
abstract class LedgerMysqlFixture {
    protected static final String INCARNATION = "ledger-test-authority-0001";
    protected static final String POOLED_SAMPLE = "pooled-sample";
    private DruidDataSource samplingPool;
    protected JdbcTemplate admin;
    protected JdbcTemplate jdbc;
    protected DriverManagerDataSource dataSource;
    protected JdbcSecurityLedger ledger;
    protected String database;

    /** 容量对照可在专用 GR 测试库启用和业务读写相同的拓扑校验。 */
    protected boolean standalone() {
        return true;
    }

    @BeforeEach
    void createIsolatedDatabase(TestInfo info) {
        String url = System.getenv("LEDGER_TEST_JDBC_URL");
        String password = System.getenv("LEDGER_TEST_JDBC_PASSWORD");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, "root", password));
        database = "ingot_ledger_it_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE " + database + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        dataSource = new DriverManagerDataSource(url.replace("/ingot_ledger_test", "/" + database), "root", password);
        if (info.getTags().contains(POOLED_SAMPLE)) samplingPool = pool(8);
        jdbc = new JdbcTemplate(samplingPool == null ? dataSource : samplingPool);
        migrate();
        new ResourceDatabasePopulator(new ClassPathResource("sql/auth-security-ledger/retention-indexes.sql")).execute(dataSource);
        for (String migration : java.util.List.of("outbox-channel.sql", "outbox-channel-indexes.sql", "security-retention.sql", "security-recovery.sql"))
            new ResourceDatabasePopulator(new ClassPathResource("sql/auth-security-ledger/" + migration)).execute(dataSource);
        ledger = store(INCARNATION, standalone());
        ledger.initializeEmpty();
        ledger.promotePrepared();
        ledger.allowOrganizationSwitch(true);
    }

    /** 确认本次隔离负载使用单主三成员 GR 的主库。 */
    protected void assertThreeOnlineMembers() {
        assertEquals(1, jdbc.queryForObject("SELECT @@group_replication_single_primary_mode", Integer.class));
        var members = jdbc.queryForObject("""
                SELECT COUNT(*) = 3 AND SUM(member_state='ONLINE') = 3
                    AND SUM(member_id=@@server_uuid AND member_role='PRIMARY') = 1
                FROM performance_schema.replication_group_members
                """, Boolean.class);
        assertEquals(Boolean.TRUE, members, "需要三节点在线且连接指向主库");
    }

    @AfterEach
    void removeOnlyThisTestDatabase() {
        if (samplingPool != null) samplingPool.close();
        if (admin != null && database != null) admin.execute("DROP DATABASE " + database);
    }

    /** 仅供持续压测复用物理连接。调用方在消费者停止后关闭，其他用例的独立连接语义不变。 */
    protected DruidDataSource pool(int limit) {
        var pool = new DruidDataSource();
        pool.setUrl(dataSource.getUrl());
        pool.setUsername(dataSource.getUsername());
        pool.setPassword(dataSource.getPassword());
        pool.setMaxActive(limit);
        pool.setMaxWait(5000);
        return pool;
    }

    /** 仅为历史积压的消费测试构造旧版任务。 */
    protected static void legacyProjection(JdbcSecurityLedger tx, String root, String sid) {
        var entry = new LedgerEntry(LedgerProjections.OUTBOX_PREFIX + UUID.randomUUID(), 0, null, LedgerProjections.OUTBOX_PREFIX + sid, Map.of(
                LedgerField.ROOT_ID, root, LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue(), LedgerField.ATTEMPTS, "0",
                LedgerField.LEASE_FENCE, "0", LedgerField.AVAILABLE_AT, tx.now().toString()));
        if (!tx.insert(LedgerTable.OUTBOX, entry)) throw new IllegalStateException("Projection task insertion conflict");
    }

    protected void migrate() { new ResourceDatabasePopulator(new ClassPathResource("sql/auth-security-ledger/schema.sql")).execute(dataSource); }
    protected JdbcSecurityLedger store(String incarnation, boolean standalone) {
        return store(incarnation, standalone, false);
    }

    protected JdbcSecurityLedger store(String incarnation, boolean standalone, boolean clusterOutbox) {
        return store(incarnation, standalone, clusterOutbox, jdbc.getDataSource());
    }

    protected JdbcSecurityLedger store(String incarnation, boolean standalone, boolean clusterOutbox, DataSource source) {
        // 查询和物理事务必须使用同一个数据源。
        var template = new JdbcTemplate(source);
        byte[] first = new byte[32]; java.util.Arrays.fill(first, (byte) 1);
        byte[] second = new byte[32]; java.util.Arrays.fill(second, (byte) 2);
        var crypto = new LedgerCryptography("test", Map.of("test", Base64.getEncoder().encodeToString(first)), Base64.getEncoder().encodeToString(second));
        return new JdbcSecurityLedger(template, new DataSourceTransactionManager(source), new LedgerStorageGuard(template, standalone ? LedgerStorageMode.STANDALONE : LedgerStorageMode.GROUP_REPLICATION), crypto, incarnation, clusterOutbox);
    }
}
