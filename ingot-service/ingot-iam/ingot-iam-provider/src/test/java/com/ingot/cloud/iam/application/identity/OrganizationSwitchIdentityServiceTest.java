package com.ingot.cloud.iam.application.identity;

import java.util.*;
import javax.sql.DataSource;
import com.ingot.cloud.iam.api.model.dto.user.*;
import com.ingot.cloud.iam.infrastructure.persistence.*;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.*;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.OrganizationQuery;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>使用真实 MPJ 分页验证账号关系隔离、来源失效和零候选/搜索空态的不同计数。</p>
 * @author jy
 * @since 1.0.0
 */
class OrganizationSwitchIdentityServiceTest {
    private static DataSource source;
    private JdbcTemplate jdbc;
    private OrganizationSwitchIdentityService service;
    private AccountCredentialRepository accounts;

    @BeforeAll static void source() { source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""); }
    @BeforeEach void setup() {
        jdbc = new JdbcTemplate(source);
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("CREATE TABLE iam_account(id BIGINT PRIMARY KEY,enabled BOOLEAN,deleted_at TIMESTAMP,version BIGINT)");
        jdbc.execute("CREATE TABLE iam_tenant(id BIGINT PRIMARY KEY,name VARCHAR(100),avatar VARCHAR(100),owner_member_id BIGINT,plan_id BIGINT,enabled BOOLEAN,version BIGINT,created_at TIMESTAMP,updated_at TIMESTAMP,deleted_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE iam_tenant_member(id BIGINT PRIMARY KEY,account_id BIGINT,tenant_id BIGINT,status VARCHAR(16),version BIGINT)");
        jdbc.update("INSERT INTO iam_account VALUES(1,TRUE,NULL,1),(2,TRUE,NULL,1)");
        jdbc.update("INSERT INTO iam_tenant(id,name,enabled,version) VALUES(10,'当前组织',TRUE,1),(20,'研发',TRUE,1),(30,'销售',TRUE,1),(40,'停用',FALSE,1),(50,'他人组织',TRUE,1)");
        jdbc.update("INSERT INTO iam_tenant_member VALUES(101,1,10,'ACTIVE',1),(201,1,20,'ACTIVE',1),(301,1,30,'ACTIVE',1),(401,1,40,'ACTIVE',1),(501,2,50,'ACTIVE',1)");
        accounts = mock(AccountCredentialRepository.class);
        when(accounts.findById(1)).thenReturn(Optional.of(new AccountCredentialRepository.AccountCredentials(1,
                "alice", "not-returned", null, null, true, false, null, null, 1, null, null)));
        service = new OrganizationSwitchIdentityService(accounts, IamMybatisTestAccess.identity(source),
                IamMybatisTestAccess.mapper(source, IamTenantMapper.class), IamMybatisTestAccess.mapper(source, IamTenantMemberMapper.class));
    }

    @Test void relationshipPaginationExcludesCurrentDisabledAndOtherAccounts() {
        var result = service.query(query(1, 1, ""));
        assertEquals(2, result.switchableTotal());
        assertEquals(2, result.total());
        assertEquals(List.of("20"), result.records().stream().map(t -> t.id()).toList());
        assertEquals(List.of("30"), service.query(query(2, 1, "")).records().stream().map(t -> t.id()).toList());
        assertTrue(result.currentTenantAccessible());
    }

    @Test void searchEmptyIsDifferentFromNoSwitchableOrganizations() {
        var emptySearch = service.query(query(1, 20, "不存在"));
        assertEquals(0, emptySearch.total());
        assertEquals(2, emptySearch.switchableTotal());
        jdbc.update("UPDATE iam_tenant_member SET status='SUSPENDED' WHERE tenant_id IN (20,30)");
        var noCandidates = service.query(query(1, 20, ""));
        assertEquals(0, noCandidates.switchableTotal());
        assertTrue(noCandidates.records().isEmpty());
    }

    @Test void invalidOriginalMembershipStillAllowsOtherTargetButGlobalLockRejects() {
        jdbc.update("UPDATE iam_tenant_member SET status='REMOVED' WHERE tenant_id=10");
        assertFalse(service.query(query(1, 20, "")).currentTenantAccessible());
        assertEquals("201", service.identity(new OrganizationIdentityQuery("1", "20")).context().memberId());
        assertThrows(BizException.class, () -> service.identity(new OrganizationIdentityQuery("1", "50")));
        when(accounts.locked(1)).thenReturn(true);
        assertThrows(BizException.class, () -> service.query(query(1, 20, "")));
    }
    @Test void recoveryAccountDoesNotRequireMembershipButAlwaysChecksAccountGate() {
        jdbc.update("UPDATE iam_tenant_member SET status='REMOVED' WHERE account_id=1");
        assertTrue(service.recoveryAccount(new RecoveryAccountQuery("1", false)));
        when(accounts.locked(1)).thenReturn(true);
        assertThrows(BizException.class, () -> service.recoveryAccount(new RecoveryAccountQuery("1", true)));
        when(accounts.locked(1)).thenReturn(false);
        when(accounts.findById(1)).thenReturn(Optional.empty());
        assertThrows(BizException.class, () -> service.recoveryAccount(new RecoveryAccountQuery("1", false)));
    }
    @Test void recoveryRetainsOnlyOriginalFreshCredentialPasswordGateAndRejectsInvalidIds() {
        when(accounts.findById(1)).thenReturn(Optional.of(new AccountCredentialRepository.AccountCredentials(1,
                "alice", "not-returned", null, null, true, true, null, null, 1, null, null)));
        assertTrue(service.recoveryAccount(new RecoveryAccountQuery("1", true)));
        assertThrows(BizException.class, () -> service.recoveryAccount(new RecoveryAccountQuery("1", false)));
        when(accounts.findById(1)).thenReturn(Optional.of(new AccountCredentialRepository.AccountCredentials(1,
                "alice", "not-returned", null, null, false, false, null, null, 1, null, null)));
        assertThrows(BizException.class, () -> service.recoveryAccount(new RecoveryAccountQuery("1", true)));
        for (String id : List.of("0", "-1", "not-an-id", "9999999999999999999"))
            assertThrows(BizException.class, () -> service.recoveryAccount(new RecoveryAccountQuery(id, false)));
    }
    private OrganizationAccountQuery query(int page, int size, String keyword) {
        return new OrganizationAccountQuery("1", "10", new OrganizationQuery(page, size, keyword));
    }
}
