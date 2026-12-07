package com.ingot.cloud.iam.infrastructure.security;

import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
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
 * <p>验证IAM两模式守卫保留持久性与时钟，GR故障拒绝且不触碰迁移和初始化。</p>
 * @author jy
 * @since 1.0.0
 */
class IamMutationStorageGuardTest {
    private JdbcTemplate jdbc;
    private ResultSet member;

    @BeforeEach void storage() throws Exception {
        jdbc = mock(JdbcTemplate.class); member = mock(ResultSet.class);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class))).thenReturn(true);
        when(jdbc.queryForObject(anyString(), eq(LocalDateTime.class))).thenAnswer(call -> LocalDateTime.now(ZoneOffset.UTC));
        when(jdbc.queryForObject(anyString(), eq(String.class))).thenReturn("ABORT_SERVER");
        when(member.getString(1)).thenReturn("ONLINE"); when(member.getString(2)).thenReturn("PRIMARY");
        doAnswer(call -> List.of(((RowMapper<?>) call.getArgument(1)).mapRow(member, 0)))
                .when(jdbc).query(anyString(), any(RowMapper.class));
    }
    @ParameterizedTest @EnumSource(LedgerStorageMode.class)
    void onlyGrModeUsesClusterSql(LedgerStorageMode mode) {
        new IamMutationStorageGuard(jdbc, mode).verify();
        verify(jdbc).execute("SET SESSION time_zone = '+00:00'");
        verify(jdbc, times(mode == LedgerStorageMode.GROUP_REPLICATION ? 1 : 0)).execute(contains("group_replication_consistency"));
        verify(jdbc).queryForObject(argThat(sql -> sql.contains("innodb_flush_log_at_trx_commit = 1")
                && sql.contains("sync_binlog = 1") && sql.contains("super_read_only = 0")), eq(Boolean.class));
        verify(jdbc, times(mode == LedgerStorageMode.GROUP_REPLICATION ? 1 : 0)).query(contains("replication_group_members"), any(RowMapper.class));
    }
    @ParameterizedTest @EnumSource(LedgerStorageMode.class)
    void nonDurableOrReadOnlyStorageIsRejected(LedgerStorageMode mode) {
        when(jdbc.queryForObject(anyString(), eq(Boolean.class))).thenReturn(false);
        assertThrows(DataAccessResourceFailureException.class, new IamMutationStorageGuard(jdbc, mode)::verify);
    }
    @ParameterizedTest @EnumSource(LedgerStorageMode.class)
    void skewedOrMissingClockIsRejected(LedgerStorageMode mode) {
        when(jdbc.queryForObject(anyString(), eq(LocalDateTime.class))).thenReturn(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
        assertThrows(DataAccessResourceFailureException.class, new IamMutationStorageGuard(jdbc, mode)::verify);
        when(jdbc.queryForObject(anyString(), eq(LocalDateTime.class))).thenReturn(null);
        assertThrows(DataAccessResourceFailureException.class, new IamMutationStorageGuard(jdbc, mode)::verify);
    }
    @Test void secondaryOfflineOrUnsafeExitActionIsRejected() throws Exception {
        var guard = new IamMutationStorageGuard(jdbc, LedgerStorageMode.GROUP_REPLICATION);
        when(member.getString(2)).thenReturn("SECONDARY");
        assertThrows(DataAccessResourceFailureException.class, guard::verify);
        when(member.getString(2)).thenReturn("PRIMARY"); when(member.getString(1)).thenReturn("OFFLINE");
        assertThrows(DataAccessResourceFailureException.class, guard::verify);
        when(member.getString(1)).thenReturn("ONLINE");
        when(jdbc.queryForObject(anyString(), eq(String.class))).thenReturn("READ_ONLY");
        assertThrows(DataAccessResourceFailureException.class, guard::verify);
        verify(jdbc, times(3)).execute(contains("group_replication_consistency"));
    }
    @Test void missingGrMemberOrBarrierCannotBecomeStandalone() {
        when(jdbc.query(anyString(), any(RowMapper.class))).thenReturn(List.of());
        assertThrows(DataAccessResourceFailureException.class, new IamMutationStorageGuard(jdbc, LedgerStorageMode.GROUP_REPLICATION)::verify);
        doThrow(new DataAccessResourceFailureException("unavailable")).when(jdbc).execute(contains("group_replication_consistency"));
        assertThrows(DataAccessResourceFailureException.class, new IamMutationStorageGuard(jdbc, LedgerStorageMode.GROUP_REPLICATION)::verify);
        verify(jdbc, times(2)).execute(contains("group_replication_consistency"));
    }
    @Test void absentModeIsRejectedBeforeJdbcAccess() {
        assertThrows(NullPointerException.class, () -> new IamMutationStorageGuard(jdbc, null));
        verifyNoInteractions(jdbc);
    }
}
