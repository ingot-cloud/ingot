package com.ingot.cloud.iam.application.audit;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import com.ingot.framework.audit.AuditClient;
import com.ingot.framework.audit.IamAuditPolicies;
import com.ingot.framework.audit.IamAuditPolicies.Policy;
import com.ingot.cloud.iam.infrastructure.persistence.IamMybatisTestAccess;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamAuthorizationAuditMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 通过真实事务及映射验证平台归档边界与分配证据的独立性。
 *
 * @author jy
 * @since 1.0.0
 */
class IamAuditMaintenanceTest {
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private IamAuthorizationAuditMapper audits;
    private final LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

    @BeforeEach
    void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        audits = IamMybatisTestAccess.mapper(source, IamAuthorizationAuditMapper.class);
        jdbc.execute("""
                CREATE TABLE iam_authorization_audit(id BIGINT PRIMARY KEY,event_id VARCHAR(64),actor_account_id BIGINT,
                  actor_member_id BIGINT,domain VARCHAR(16),tenant_id BIGINT,target_type VARCHAR(64),target_id VARCHAR(128),
                  change_type VARCHAR(64),safe_before VARCHAR(2000),safe_after VARCHAR(2000),revisions VARCHAR(2000),
                  delegation_id BIGINT,assignment_id BIGINT,trace_id VARCHAR(128),occurred_at TIMESTAMP(6),delivered_at TIMESTAMP(6))
                """);
        jdbc.execute("CREATE TABLE iam_authorization_audit_archive AS SELECT *,CURRENT_TIMESTAMP AS archived_at FROM iam_authorization_audit");
        jdbc.execute("CREATE TABLE iam_role_assignment(id BIGINT PRIMARY KEY,domain VARCHAR(16),tenant_id BIGINT,platform_member_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_assignment_provenance(assignment_id BIGINT PRIMARY KEY,creator_member_id BIGINT,self_assigned BOOLEAN)");
        jdbc.update("INSERT INTO iam_role_assignment VALUES (11,'PLATFORM',NULL,2)");
        jdbc.update("""
                INSERT INTO iam_authorization_audit (id,domain,tenant_id,occurred_at,trace_id) VALUES
                   (1,'PLATFORM',NULL,?,'old'),(2,'TENANT',42,?,'tenant'),(3,'PLATFORM',NULL,?,'recent')
                """, now.minusDays(800), now.minusDays(800), now);
    }

    private IamAuditMaintenance platform(Policy policy) {
        return new IamAuditMaintenance(new IamAuditPolicies(policy, new Policy(false, 180, 180)),
                audits, tx, AuditClient.local());
    }

    @Test
    void tenantRetentionPreservesOrganizationAndPlatform() {
        jdbc.update("INSERT INTO iam_authorization_audit (id,domain,tenant_id,occurred_at) VALUES (4,'TENANT',43,?)", now);
        var maintenance = new IamAuditMaintenance(new IamAuditPolicies(new Policy(true, 0, 0),
                new Policy(true, 180, 180)), audits, tx, AuditClient.local());
        maintenance.maintain();
        assertEquals(42, jdbc.queryForObject("SELECT tenant_id FROM iam_authorization_audit_archive", Integer.class));
        jdbc.update("UPDATE iam_authorization_audit_archive SET archived_at=?", now.minusDays(181));
        maintenance.maintain();
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM iam_authorization_audit_archive", Integer.class));
        assertEquals(java.util.List.of(1, 3, 4), jdbc.queryForList("SELECT id FROM iam_authorization_audit ORDER BY id", Integer.class));
    }

    @Test
    void keepsTenantEventsAndAssignmentEvidenceEvenAfterExpiry() {
        var assignment = BigInteger.valueOf(11);
        audits.recordAssignmentOrigin(assignment, BigInteger.ONE, BigInteger.ONE);
        audits.recordAssignmentOrigin(assignment, BigInteger.TWO, null);
        audits.recordAssignmentOrigin(assignment, BigInteger.ONE, null);
        platform(new Policy(true, 0, 180)).maintain();
        platform(new Policy(false, 1, 1)).maintain();
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM iam_authorization_audit", Integer.class));
        var maintenance = platform(new Policy(true, 365, 180));
        maintenance.maintain();
        maintenance.maintain();
        assertEquals(List.of(2, 3), jdbc.queryForList("SELECT id FROM iam_authorization_audit ORDER BY id", Integer.class));
        assertEquals("old", jdbc.queryForObject("SELECT trace_id FROM iam_authorization_audit_archive", String.class));
        jdbc.update("UPDATE iam_authorization_audit_archive SET archived_at=?", now.minusDays(181));
        platform(new Policy(true, 365, 0)).maintain();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM iam_authorization_audit_archive", Integer.class));
        maintenance.maintain();
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM iam_authorization_audit_archive", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT creator_member_id FROM iam_assignment_provenance WHERE self_assigned", Integer.class));
    }

    @Test
    void failedOnlineDeleteAlsoRollsBackCopy() {
        jdbc.execute("CREATE TABLE hold_reference(audit_id BIGINT, FOREIGN KEY(audit_id) REFERENCES iam_authorization_audit(id))");
        jdbc.update("INSERT INTO hold_reference VALUES (1)");
        var maintenance = platform(new Policy(true, 365, 180));
        assertThrows(org.springframework.dao.DataAccessException.class, maintenance::maintain);
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM iam_authorization_audit", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM iam_authorization_audit_archive", Integer.class));
    }
}
