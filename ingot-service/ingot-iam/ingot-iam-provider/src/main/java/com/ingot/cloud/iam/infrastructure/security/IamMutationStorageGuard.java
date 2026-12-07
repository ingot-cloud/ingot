package com.ingot.cloud.iam.infrastructure.security;

import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.NonNull;
import com.ingot.framework.commons.model.security.LedgerStorageMode;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * <p>按显式拓扑检查UTC与落盘；GR额外检查主节点及一致性屏障，不自动降级。</p>
 * @author jy
 * @since 1.0.0
 */
@RequiredArgsConstructor
public final class IamMutationStorageGuard {
    private static final long MAX_CLOCK_SKEW_SECONDS = 2;
    private static final String ONLINE = "ONLINE";
    private static final String PRIMARY = "PRIMARY";
    private static final String ABORT_SERVER = "ABORT_SERVER";
    private final JdbcTemplate jdbc;
    @NonNull
    private final LedgerStorageMode storageMode;

    /** 检查失败必须中止事务，不得由调用方转为缓存认证。 */
    public void verify() {
        jdbc.execute("SET SESSION time_zone = '+00:00'");
        if (storageMode == LedgerStorageMode.GROUP_REPLICATION) jdbc.execute("SET SESSION group_replication_consistency = 'BEFORE_AND_AFTER'");
        Boolean durable = jdbc.queryForObject(
                "SELECT @@innodb_flush_log_at_trx_commit = 1 AND @@sync_binlog = 1 AND @@super_read_only = 0", Boolean.class);
        if (!Boolean.TRUE.equals(durable)) throw unavailable();
        var utc = jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", java.time.LocalDateTime.class);
        if (utc == null || java.time.Duration.between(utc.toInstant(java.time.ZoneOffset.UTC), java.time.Instant.now()).abs()
                .compareTo(java.time.Duration.ofSeconds(MAX_CLOCK_SKEW_SECONDS)) > 0) throw unavailable();
        if (storageMode == LedgerStorageMode.GROUP_REPLICATION) {
            List<Boolean> primary = jdbc.query("SELECT MEMBER_STATE, MEMBER_ROLE FROM performance_schema.replication_group_members "
                            + "WHERE MEMBER_ID = @@server_uuid", (rs, row) -> ONLINE.equals(rs.getString(1)) && PRIMARY.equals(rs.getString(2)));
            String exitAction = jdbc.queryForObject("SELECT @@group_replication_exit_state_action", String.class);
            if (primary.size() != 1 || !primary.getFirst() || !ABORT_SERVER.equals(exitAction)) throw unavailable();
        }
    }

    private DataAccessResourceFailureException unavailable() {
        return new DataAccessResourceFailureException("IAM mutation authority is unavailable");
    }
}
