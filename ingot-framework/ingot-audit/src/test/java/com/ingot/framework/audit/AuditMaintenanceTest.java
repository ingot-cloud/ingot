package com.ingot.framework.audit;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>用真实事务验证两阶段开关、UTC 边界、批次上限和行数异常回滚。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class AuditMaintenanceTest {
    private static final Instant NOW = Instant.parse("2026-12-22T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.ofHours(8));
    private static final long EXPIRED = NOW.minus(Duration.ofDays(30)).toEpochMilli();
    private static final Policy ENABLED = new Policy(true, 30, true);
    private JdbcTemplate db;
    private TransactionTemplate tx;

    /**
     * <p>测试时独立控制在线和归档阶段。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    private record Policy(boolean enabled, int archiveDays, boolean hasOnlineExpiry) implements AuditRetention {
    }

    @BeforeEach
    void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        db.execute("CREATE TABLE audit_log(id INT PRIMARY KEY, occurred_at BIGINT)");
        db.execute("CREATE TABLE archive_log(id INT PRIMARY KEY, archived_at BIGINT)");
    }

    @Test
    void expiresOnlySelectedStagesAndRestartsRetentionAtCopyTime() {
        db.update("INSERT INTO audit_log VALUES (1,?),(2,?)", EXPIRED, EXPIRED + 1);
        db.update("INSERT INTO archive_log VALUES (3,?),(4,?)", EXPIRED, EXPIRED + 1);
        var job = new Job();
        job.runBatches(new Policy(false, 30, true), CLOCK, tx);
        assertRows(2, 2);
        job.runBatches(new Policy(true, 0, true), CLOCK, tx);
        assertRows(1, 3);
        assertEquals(NOW.toEpochMilli(), db.queryForObject("SELECT archived_at FROM archive_log WHERE id=1", Long.class));
        job.runBatches(new Policy(true, 30, false), CLOCK, tx);
        assertRows(1, 2);
        assertEquals(List.of(1, 4), db.queryForList("SELECT id FROM archive_log ORDER BY id", Integer.class));
        assertThrows(IllegalArgumentException.class, () -> AuditRetention.validate(30, 0, -1));
    }

    @Test
    void rollsBackCopyDeletionAndPurgeWhenAffectedCountsDisagree() {
        db.update("INSERT INTO audit_log VALUES (1,?)", EXPIRED);
        var copyMismatch = new Job() {
            @Override
            protected int archive(List<Integer> ids, Instant at) {
                super.archive(ids, at);
                return 0;
            }
        };
        assertThrows(IllegalStateException.class, () -> copyMismatch.runBatches(ENABLED, CLOCK, tx));
        assertRows(1, 0);
        var deletionMismatch = new Job() {
            @Override
            protected int removeOnline(List<Integer> ids) {
                super.removeOnline(ids);
                return 0;
            }
        };
        assertThrows(IllegalStateException.class, () -> deletionMismatch.runBatches(ENABLED, CLOCK, tx));
        assertRows(1, 0);
        db.update("INSERT INTO archive_log VALUES (2,?)", EXPIRED);
        var purgeMismatch = new Job() {
            @Override
            protected int purge(List<Integer> ids) {
                super.purge(ids);
                return 0;
            }
        };
        assertThrows(IllegalStateException.class, () -> purgeMismatch.runBatches(ENABLED, CLOCK, tx));
        assertRows(1, 1);
    }

    @Test
    void boundsBothStagesAndResumesNextRun() {
        db.update("INSERT INTO audit_log SELECT X,? FROM SYSTEM_RANGE(1,2001)", EXPIRED);
        db.update("INSERT INTO archive_log SELECT X,? FROM SYSTEM_RANGE(3000,5000)", EXPIRED);
        var job = new Job();
        job.runBatches(ENABLED, CLOCK, tx);
        assertRows(1, 2001);
        job.runBatches(ENABLED, CLOCK, tx);
        assertRows(0, 2001);
    }

    private void assertRows(int online, int archived) {
        assertEquals(online, db.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class));
        assertEquals(archived, db.queryForObject("SELECT COUNT(*) FROM archive_log", Integer.class));
    }

    /**
     * <p>以 H2 模拟本地锁行与归档表。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    private class Job extends AuditMaintenance<Integer> {
        private final NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(db);

        @Override
        protected List<Integer> lockOnline(Instant now, int limit) {
            return db.queryForList("SELECT id FROM audit_log WHERE occurred_at<=? ORDER BY id LIMIT ? FOR UPDATE",
                    Integer.class, cutoff(now, 30).toEpochMilli(), limit);
        }

        @Override
        protected int archive(List<Integer> ids, Instant at) {
            return named.update("INSERT INTO archive_log SELECT id,:at FROM audit_log WHERE id IN (:ids)",
                    Map.of("ids", ids, "at", at.toEpochMilli()));
        }

        @Override
        protected int removeOnline(List<Integer> ids) {
            return named.update("DELETE FROM audit_log WHERE id IN (:ids)", Map.of("ids", ids));
        }

        @Override
        protected List<Integer> lockExpired(Instant cutoff, int limit) {
            return db.queryForList("SELECT id FROM archive_log WHERE archived_at<=? ORDER BY id LIMIT ? FOR UPDATE",
                    Integer.class, cutoff.toEpochMilli(), limit);
        }

        @Override
        protected int purge(List<Integer> ids) {
            return named.update("DELETE FROM archive_log WHERE id IN (:ids)", Map.of("ids", ids));
        }
    }
}
