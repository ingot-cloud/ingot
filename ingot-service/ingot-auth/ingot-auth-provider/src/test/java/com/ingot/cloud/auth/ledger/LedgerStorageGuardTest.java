package com.ingot.cloud.auth.ledger;

import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import com.ingot.framework.commons.model.security.LedgerStorageMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * <p>验证两模式的真实SQL边界、持久性/时钟拒绝和GR故障不降级，不运行DDL。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerStorageGuardTest {
    private JdbcTemplate jdbc;
    private ResultSet facts;

    @BeforeEach void storage() throws Exception {
        jdbc = mock(JdbcTemplate.class); facts = mock(ResultSet.class);
        when(facts.getBoolean("durable")).thenReturn(true);
        when(facts.getObject("utc", LocalDateTime.class)).thenAnswer(call -> LocalDateTime.now(ZoneOffset.UTC));
        when(facts.getString("member_state")).thenReturn("ONLINE");
        when(facts.getString("member_role")).thenReturn("PRIMARY");
        when(facts.getString("exit_action")).thenReturn("ABORT_SERVER");
        doAnswer(call -> ((RowMapper<?>) call.getArgument(1)).mapRow(facts, 0))
                .when(jdbc).queryForObject(anyString(), any(RowMapper.class));
    }
    @ParameterizedTest @EnumSource(LedgerStorageMode.class)
    void onlineReadChecksStorageBeforeControlInOneQuery(LedgerStorageMode mode) throws Exception {
        doAnswer(call -> ((RowMapper<?>) call.getArgument(1)).mapRow(facts, 0))
                .when(jdbc).queryForObject(anyString(), any(RowMapper.class), eq("control"), eq("deployment"));
        var guard = new LedgerStorageGuard(jdbc, mode);
        var control = mock(org.springframework.jdbc.core.RowCallbackHandler.class);
        guard.verifyOnline("control", "deployment", control);
        verify(control).processRow(facts);
        verify(jdbc).queryForObject(argThat((String sql) -> sql.contains("gate.authority_incarnation=?")
                && sql.contains("UTC_TIMESTAMP(6)") && sql.contains("replication_group_members")
                == (mode == LedgerStorageMode.GROUP_REPLICATION)), any(RowMapper.class), eq("control"), eq("deployment"));
        verify(jdbc, never()).queryForObject(anyString(), any(RowMapper.class));
        when(facts.getBoolean("durable")).thenReturn(false);
        assertThrows(DataAccessResourceFailureException.class, () -> guard.verifyOnline("control", "deployment", control));
        when(facts.getBoolean("durable")).thenReturn(true);
        when(facts.getObject("utc", LocalDateTime.class)).thenReturn(null);
        assertThrows(DataAccessResourceFailureException.class, () -> guard.verifyOnline("control", "deployment", control));
        verifyNoMoreInteractions(control);
    }

    @ParameterizedTest @EnumSource(LedgerStorageMode.class)
    void onlyGrModeUsesClusterSql(LedgerStorageMode mode) {
        new LedgerStorageGuard(jdbc, mode).verify();
        verify(jdbc).execute(argThat((String sql) -> sql.contains("time_zone")
                && sql.contains("group_replication_consistency") == (mode == LedgerStorageMode.GROUP_REPLICATION)));
        verify(jdbc).queryForObject(argThat((String sql) -> sql.contains("innodb_flush_log_at_trx_commit = 1")
                && sql.contains("sync_binlog = 1") && sql.contains("super_read_only = 0")
                && sql.contains("replication_group_members") == (mode == LedgerStorageMode.GROUP_REPLICATION)), any(RowMapper.class));
    }
    @ParameterizedTest @EnumSource(LedgerStorageMode.class)
    void nonDurableOrReadOnlyStorageIsRejected(LedgerStorageMode mode) throws Exception {
        when(facts.getBoolean("durable")).thenReturn(false);
        assertThrows(DataAccessResourceFailureException.class, new LedgerStorageGuard(jdbc, mode)::verify);
    }
    @ParameterizedTest @EnumSource(LedgerStorageMode.class)
    void skewedOrMissingClockIsRejected(LedgerStorageMode mode) throws Exception {
        when(facts.getObject("utc", LocalDateTime.class)).thenReturn(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
        assertThrows(DataAccessResourceFailureException.class, new LedgerStorageGuard(jdbc, mode)::verify);
        when(facts.getObject("utc", LocalDateTime.class)).thenReturn(null);
        assertThrows(DataAccessResourceFailureException.class, new LedgerStorageGuard(jdbc, mode)::verify);
    }
    @Test void badGrRoleStateOrExitActionNeverFallsBack() throws Exception {
        for (String field : new String[]{"member_state", "member_role", "exit_action"}) {
            when(facts.getString(field)).thenReturn("UNSAFE");
            assertThrows(DataAccessResourceFailureException.class, new LedgerStorageGuard(jdbc, LedgerStorageMode.GROUP_REPLICATION)::verify);
            when(facts.getString(field)).thenReturn(switch (field) {
                case "member_state" -> "ONLINE"; case "member_role" -> "PRIMARY"; default -> "ABORT_SERVER";
            });
        }
        verify(jdbc, times(3)).execute(contains("group_replication_consistency"));
    }
    @Test void unavailableGrBarrierIsNotRetriedAsStandalone() {
        doThrow(new DataAccessResourceFailureException("unavailable")).when(jdbc).execute(anyString());
        assertThrows(DataAccessResourceFailureException.class, new LedgerStorageGuard(jdbc, LedgerStorageMode.GROUP_REPLICATION)::verify);
        verify(jdbc, times(1)).execute(contains("group_replication_consistency"));
        verify(jdbc, never()).queryForObject(anyString(), any(RowMapper.class));
    }
    @Test void absentModeIsRejectedBeforeJdbcAccess() {
        assertThrows(NullPointerException.class, () -> new LedgerStorageGuard(jdbc, null));
        verifyNoInteractions(jdbc);
    }
}
