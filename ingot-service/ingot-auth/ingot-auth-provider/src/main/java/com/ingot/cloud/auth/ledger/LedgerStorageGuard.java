package com.ingot.cloud.auth.ledger;

import lombok.RequiredArgsConstructor;
import lombok.NonNull;
import com.ingot.framework.commons.model.security.LedgerStorageMode;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * <p>按显式拓扑检查UTC与落盘；GR额外核对主节点及一致性屏障，故障不降级。</p>
 * @author jy
 * @since 1.0.0
 */
@RequiredArgsConstructor
public final class LedgerStorageGuard {
    private static final long MAX_CLOCK_SKEW_SECONDS = 2;
    private static final String ONLINE = "ONLINE";
    private static final String PRIMARY = "PRIMARY";
    private static final String ABORT_SERVER = "ABORT_SERVER";
    private final JdbcTemplate jdbc;
    @NonNull
    private final LedgerStorageMode storageMode;

    /** 检查失败必须中止事务，不得由调用方转为缓存认证。 */
    public void verify() {
        boolean groupReplication = storageMode == LedgerStorageMode.GROUP_REPLICATION;
        jdbc.execute("SET SESSION time_zone = '+00:00'"
                + (groupReplication ? ", SESSION group_replication_consistency = 'BEFORE_AND_AFTER'" : ""));
        String facts = "SELECT @@innodb_flush_log_at_trx_commit = 1 AND @@sync_binlog = 1 AND @@super_read_only = 0 AS durable, UTC_TIMESTAMP(6) AS utc"
                + (groupReplication ? ", (SELECT MEMBER_STATE FROM performance_schema.replication_group_members WHERE MEMBER_ID=@@server_uuid) AS member_state,"
                    + " (SELECT MEMBER_ROLE FROM performance_schema.replication_group_members WHERE MEMBER_ID=@@server_uuid) AS member_role,"
                    + " @@group_replication_exit_state_action AS exit_action" : "");
        jdbc.queryForObject(facts, (rs, row) -> {
            var utc = rs.getObject("utc", java.time.LocalDateTime.class);
            if (!rs.getBoolean("durable") || utc == null
                    || java.time.Duration.between(utc.toInstant(java.time.ZoneOffset.UTC), java.time.Instant.now()).abs()
                        .compareTo(java.time.Duration.ofSeconds(MAX_CLOCK_SKEW_SECONDS)) > 0
                    || (groupReplication && (!ONLINE.equals(rs.getString("member_state"))
                        || !PRIMARY.equals(rs.getString("member_role")) || !ABORT_SERVER.equals(rs.getString("exit_action"))))) throw unavailable();
            return Boolean.TRUE;
        });
    }

    private DataAccessResourceFailureException unavailable() {
        return new DataAccessResourceFailureException("Security ledger authority is unavailable");
    }
}
