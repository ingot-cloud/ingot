package com.ingot.cloud.iam.application.authorization.evaluation;

import com.ingot.cloud.iam.domain.authorization.AuthorizationView;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import javax.sql.DataSource;

import com.ingot.framework.cache.spi.LayeredCache;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.iam.IamAction;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>
 * 验证组展开并入有效授权、租户域缺少开通时失败关闭，以及快照期限与写操作的缓存边界。
 * </p>
 *
 * @author jy
 * @since 1.0.0
 */
class AuthorizationEvaluatorTest {

    private JdbcTemplate jdbc;

    private AuthorizationEvaluator evaluator;

    /** 整个类共用一个库，避免每个用例重建一份 MyBatis 配置。 */
    private static DataSource dataSource;

    private static final AuthorizationContext PLATFORM = new AuthorizationContext(AuthorizationDomain.PLATFORM, null,
            "1", "1001");

    private static final AuthorizationContext TENANT = new AuthorizationContext(AuthorizationDomain.TENANT, "10", "1",
            "101");

    private static final Duration MAX_HOT_WINDOW = Duration.ofSeconds(30);

    @BeforeAll
    static void source() {
        // INIT 让每个连接都按 UTC 会话运行，与生产库一致，期限比较不受运行机器时区影响。
        dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;INIT=SET TIME ZONE 'UTC'", "sa", "");
    }

    @BeforeEach
    void database() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("CREATE TABLE iam_assignment_provenance(assignment_id BIGINT PRIMARY KEY,"
                + "creator_member_id BIGINT,self_assigned BOOLEAN NOT NULL)");
        jdbc.execute("CREATE TABLE iam_authorization_audit(domain VARCHAR(16), target_type VARCHAR(64), target_id VARCHAR(128), actor_member_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_application(id BIGINT PRIMARY KEY, domain VARCHAR(16), enabled BOOLEAN)");
        jdbc.execute(
                "CREATE TABLE iam_action(id BIGINT PRIMARY KEY, application_id BIGINT, code VARCHAR(192), enabled BOOLEAN)");
        jdbc.execute("CREATE TABLE iam_role_definition(id BIGINT PRIMARY KEY, enabled BOOLEAN)");
        jdbc.execute("CREATE TABLE iam_role_revision(id BIGINT PRIMARY KEY, role_id BIGINT, base_revision_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_role_grant(revision_id BIGINT, action_id BIGINT, scopes VARCHAR(128))");
        jdbc.execute(
                "CREATE TABLE iam_role_delta(revision_id BIGINT, action_id BIGINT, operation VARCHAR(32), scopes VARCHAR(128))");
        jdbc.execute("""
                CREATE TABLE iam_role_assignment(id BIGINT PRIMARY KEY, domain VARCHAR(16), tenant_id BIGINT,
                  subject_type VARCHAR(16), platform_member_id BIGINT, platform_group_id BIGINT,
                  tenant_member_id BIGINT, tenant_group_id BIGINT, revision_id BIGINT, status VARCHAR(16),
                  valid_from TIMESTAMP, valid_until TIMESTAMP, delegation_grant_id BIGINT, scope_bindings VARCHAR(512))
                """);
        jdbc.execute("CREATE TABLE iam_platform_group_member(group_id BIGINT, member_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_tenant_group_member(tenant_id BIGINT, group_id BIGINT, member_id BIGINT)");
        jdbc.execute(
                "CREATE TABLE iam_delegation_grant(id BIGINT PRIMARY KEY, status VARCHAR(16), valid_from TIMESTAMP, valid_until TIMESTAMP)");
        jdbc.execute("CREATE TABLE iam_delegation_role_revision(delegation_id BIGINT, revision_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_delegation_recipient_member(delegation_id BIGINT, tenant_id BIGINT,"
                + " platform_member_id BIGINT, tenant_member_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_delegation_recipient_department(delegation_id BIGINT, tenant_id BIGINT,"
                + " department_id BIGINT, include_descendants BOOLEAN DEFAULT FALSE)");
        jdbc.execute("CREATE TABLE iam_delegation_action_ceiling(delegation_id BIGINT, action_id BIGINT,"
                + " scopes VARCHAR(128), scope_bindings VARCHAR(512))");
        jdbc.execute("""
                CREATE TABLE iam_tenant_app_entitlement(tenant_id BIGINT, application_id BIGINT, enabled BOOLEAN,
                  valid_from TIMESTAMP, valid_until TIMESTAMP)
                """);
        jdbc.execute(
                "CREATE TABLE iam_app_audience(tenant_id BIGINT, application_id BIGINT, enabled BOOLEAN, audience_kind VARCHAR(16))");
        jdbc.execute("CREATE TABLE iam_audience_member(tenant_id BIGINT, application_id BIGINT, member_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_audience_group(tenant_id BIGINT, application_id BIGINT, group_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_audience_department(tenant_id BIGINT, application_id BIGINT,"
                + " department_id BIGINT, include_descendants BOOLEAN DEFAULT FALSE)");
        jdbc.execute("CREATE TABLE iam_member_department(tenant_id BIGINT, department_id BIGINT, member_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_department(id BIGINT, tenant_id BIGINT, parent_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_tenant_group_department(tenant_id BIGINT, group_id BIGINT,"
                + " department_id BIGINT, include_descendants BOOLEAN DEFAULT FALSE)");
        jdbc.update("INSERT INTO iam_application VALUES (1,'PLATFORM',TRUE),(2,'TENANT',TRUE)");
        jdbc.update("INSERT INTO iam_action VALUES (11,1,?,TRUE),(12,2,?,TRUE)", IamAction.VALUE_PLATFORM_TENANT_CREATE,
                IamAction.VALUE_TENANT_MEMBER_STATUS);
        jdbc.update("INSERT INTO iam_role_definition VALUES (21,TRUE),(22,TRUE)");
        jdbc.update("INSERT INTO iam_role_revision VALUES (31,21,NULL),(32,22,NULL)");
        jdbc.update("INSERT INTO iam_role_grant VALUES (31,11,'[]'),(32,12,'[]')");
        jdbc.update(
                """
                        INSERT INTO iam_role_assignment(id,domain,tenant_id,subject_type,platform_member_id,platform_group_id,tenant_member_id,tenant_group_id,revision_id,status,valid_from,valid_until,delegation_grant_id,scope_bindings) VALUES
                        (41,'PLATFORM',NULL,'GROUP',NULL,501,NULL,NULL,31,'ACTIVE',TIMESTAMP '2000-01-01 00:00:00',NULL,NULL,'{}'),
                        (42,'TENANT',10,'MEMBER',NULL,NULL,101,NULL,32,'ACTIVE',TIMESTAMP '2000-01-01 00:00:00',NULL,NULL,'{}')
                        """);
        jdbc.update("INSERT INTO iam_platform_group_member VALUES (501,1001)");
        jdbc.execute("ALTER TABLE iam_role_assignment ADD revision_kind VARCHAR(24) DEFAULT 'PLATFORM_CUSTOM'");
        jdbc.execute("ALTER TABLE iam_delegation_grant ADD domain VARCHAR(16)");
        jdbc.execute("ALTER TABLE iam_delegation_grant ADD tenant_id BIGINT");
        jdbc.execute("ALTER TABLE iam_delegation_grant ADD platform_administrator_id BIGINT DEFAULT 9999");
        jdbc.execute("ALTER TABLE iam_delegation_grant ADD version BIGINT DEFAULT 0");
        jdbc.execute("ALTER TABLE iam_delegation_grant ADD assignment_duration_mode VARCHAR(16) DEFAULT 'UNLIMITED'");
        jdbc.execute("ALTER TABLE iam_delegation_grant ADD max_assignment_duration_seconds BIGINT");
        jdbc.execute("ALTER TABLE iam_delegation_grant ADD max_assignment_duration_nanos INT DEFAULT 0");
        jdbc.execute("ALTER TABLE iam_action ADD resource_id BIGINT DEFAULT 5");
        jdbc.execute("CREATE TABLE iam_resource(id BIGINT PRIMARY KEY, enabled BOOLEAN)");
        jdbc.update("INSERT INTO iam_resource VALUES (5,TRUE)");
        int entryId = 100;
        for (IamAction entry : List.of(IamAction.PLATFORM_ASSIGNMENT_READ, IamAction.PLATFORM_ASSIGNMENT_CREATE,
                IamAction.PLATFORM_ASSIGNMENT_UPDATE, IamAction.PLATFORM_ASSIGNMENT_DELETE)) {
            jdbc.update("INSERT INTO iam_action(id,application_id,code,enabled,resource_id) VALUES (?,1,?,TRUE,5)",
                    entryId++, entry.getCode());
        }
        jdbc.execute("ALTER TABLE iam_role_definition ADD domain VARCHAR(16) DEFAULT 'PLATFORM'");
        jdbc.execute("ALTER TABLE iam_role_definition ADD tenant_id BIGINT");
        jdbc.execute("ALTER TABLE iam_role_definition ADD kind VARCHAR(24) DEFAULT 'PLATFORM_CUSTOM'");
        jdbc.execute("ALTER TABLE iam_role_definition ADD code VARCHAR(64)");
        jdbc.execute("ALTER TABLE iam_role_revision ADD kind VARCHAR(24) DEFAULT 'PLATFORM_CUSTOM'");
        jdbc.execute("ALTER TABLE iam_role_revision ADD revision BIGINT DEFAULT 1");
        jdbc.execute("ALTER TABLE iam_role_revision ADD metadata_overrides VARCHAR(1024) DEFAULT '{}'");
        jdbc.execute("ALTER TABLE iam_role_revision ADD resource_field_permissions VARCHAR(4096) DEFAULT '{}'");
        jdbc.execute("ALTER TABLE iam_role_revision ADD version_name VARCHAR(64)");
        jdbc.execute("ALTER TABLE iam_role_revision ADD remark VARCHAR(256)");
        jdbc.execute("ALTER TABLE iam_role_revision ADD metadata_version BIGINT DEFAULT 0");
        jdbc.execute("ALTER TABLE iam_role_revision ADD published_at TIMESTAMP");
        jdbc.execute("ALTER TABLE iam_resource ADD application_id BIGINT DEFAULT 1");
        jdbc.execute("ALTER TABLE iam_application ADD code VARCHAR(64)");
        jdbc.update("UPDATE iam_application SET code='iam-platform' WHERE id=1");
        jdbc.execute("CREATE TABLE iam_platform_member(id BIGINT PRIMARY KEY,account_id BIGINT,status VARCHAR(16))");
        jdbc.execute("CREATE TABLE iam_account(id BIGINT PRIMARY KEY,enabled BOOLEAN,deleted_at TIMESTAMP)");
        jdbc.execute("ALTER TABLE iam_account ADD COLUMN must_change_password BOOLEAN DEFAULT FALSE NOT NULL");
        jdbc.execute("CREATE TABLE fw_security_account_lock_state(user_id BIGINT,user_type VARCHAR(16),locked BOOLEAN,locked_until TIMESTAMP,pending_auto_lock_id VARCHAR(64))");
        jdbc.update("INSERT INTO iam_account(id,enabled,deleted_at) VALUES (1,TRUE,NULL)");
        jdbc.update("INSERT INTO iam_platform_member VALUES (1001,1,'ACTIVE')");
        jdbc.execute("CREATE TABLE iam_tenant_member(id BIGINT PRIMARY KEY,tenant_id BIGINT,account_id BIGINT,status VARCHAR(16))");
        jdbc.update("INSERT INTO iam_tenant_member VALUES (101,10,1,'ACTIVE'),(9999,10,1,'ACTIVE')");
        jdbc.execute("CREATE TABLE iam_tenant(id BIGINT PRIMARY KEY,owner_member_id BIGINT,version BIGINT DEFAULT 0,enabled BOOLEAN DEFAULT TRUE,deleted_at TIMESTAMP)");
        jdbc.update("INSERT INTO iam_tenant(id,owner_member_id) VALUES(10,9999)");
        jdbc.execute("ALTER TABLE iam_tenant_member ADD display_name VARCHAR(128)");
        jdbc.execute("CREATE TABLE iam_tenant_group(id BIGINT PRIMARY KEY,tenant_id BIGINT,name VARCHAR(128))");
        jdbc.execute("ALTER TABLE iam_application ADD name VARCHAR(128)");
        jdbc.execute("ALTER TABLE iam_application ADD icon VARCHAR(128)");
        jdbc.execute("ALTER TABLE iam_application ADD sort_order INT DEFAULT 0");
        jdbc.execute("ALTER TABLE iam_resource ADD name VARCHAR(128)");
        jdbc.execute("ALTER TABLE iam_resource ADD scope_capabilities VARCHAR(1024) DEFAULT '[\"ALL\"]'");
        jdbc.execute("ALTER TABLE iam_action ADD name VARCHAR(128)");
        jdbc.execute("ALTER TABLE iam_role_definition ADD name VARCHAR(128)");
        jdbc.execute("ALTER TABLE iam_role_definition ADD description VARCHAR(512)");
        jdbc.execute("ALTER TABLE iam_role_definition ADD group_name VARCHAR(128)");
        jdbc.execute("ALTER TABLE iam_role_definition ADD version BIGINT DEFAULT 0");
        jdbc.execute("ALTER TABLE iam_role_definition ADD current_revision_id BIGINT");
        jdbc.update("UPDATE iam_role_definition SET domain='TENANT',kind='SHARED',current_revision_id=32 WHERE id=22");
        jdbc.execute("ALTER TABLE iam_role_assignment ADD role_id BIGINT DEFAULT 22");
        jdbc.execute("ALTER TABLE iam_role_assignment ADD role_kind VARCHAR(24) DEFAULT 'SHARED'");
        jdbc.execute("ALTER TABLE iam_role_assignment ADD role_tenant_key BIGINT DEFAULT 0");
        jdbc.execute("ALTER TABLE iam_role_assignment ADD source VARCHAR(16) DEFAULT 'MANUAL'");
        jdbc.execute("ALTER TABLE iam_role_assignment ADD version BIGINT DEFAULT 0");
        jdbc.execute("ALTER TABLE iam_role_assignment ADD created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP");
        jdbc.execute("CREATE TABLE iam_role_parameter(revision_id BIGINT,parameter_key VARCHAR(128),binding_kind VARCHAR(16),resource_id BIGINT)");
        jdbc.execute("ALTER TABLE iam_delegation_recipient_member ADD domain VARCHAR(16) DEFAULT 'TENANT'");
        jdbc.execute("ALTER TABLE iam_delegation_grant ADD tenant_administrator_id BIGINT DEFAULT 9999");
        jdbc.execute("ALTER TABLE iam_delegation_grant ADD created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP");
        jdbc.execute("CREATE TABLE iam_delegation_role(delegation_id BIGINT,role_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_delegation_resource_ceiling(delegation_id BIGINT,resource_id BIGINT,scopes VARCHAR(1024),scope_bindings VARCHAR(1024))");
        for(var table:List.of("iam_application","iam_action","iam_resource","iam_account","iam_tenant_member","iam_department","iam_tenant_group","iam_tenant_app_entitlement","iam_app_audience"))jdbc.execute("ALTER TABLE "+table+" ADD version BIGINT DEFAULT 0");
        for(var table:List.of("iam_tenant_app_entitlement","iam_app_audience"))jdbc.execute("ALTER TABLE "+table+" ADD id BIGINT DEFAULT 0");
        jdbc.execute("CREATE TABLE iam_field_policy(tenant_id BIGINT,version BIGINT,default_revision_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_default_policy_revision(id BIGINT,revision BIGINT)");
        jdbc.execute("CREATE TABLE iam_menu(id BIGINT,application_id BIGINT,version BIGINT)");
        jdbc.update("UPDATE iam_application SET code='iam-tenant',name='组织治理' WHERE id=2");
        jdbc.update("INSERT INTO iam_resource(id,application_id,name,enabled) VALUES(6,2,'成员',TRUE)");
        jdbc.update("UPDATE iam_action SET resource_id=6,name='成员状态' WHERE id=12");
        evaluator = com.ingot.cloud.iam.infrastructure.persistence.IamMybatisTestAccess.evaluator(dataSource);
    }

    @Test
    void memberUpdateChecksLivePermissionsWithoutConsumingOrReplacingTheFullVersion() {
        entitleTenantApplication();
        jdbc.update("UPDATE iam_tenant SET owner_member_id=101 WHERE id=10");
        jdbc.update("INSERT INTO iam_action(id,application_id,resource_id,code,name,enabled) "
                + "VALUES(140,2,6,?,'编辑',TRUE)", IamAction.VALUE_TENANT_MEMBER_UPDATE);
        var before = evaluator.evaluateForExecution(TENANT, true);
        var permissions = evaluator.tenantMemberPermissions(TENANT);
        assertEquals(before.actionCodes(), permissions.actionCodes());
        assertEquals(before.scopes(), permissions.scopes());
        assertEquals(before.governedCodes(), permissions.governedCodes());
        assertThrows(IllegalStateException.class, permissions::version);
        evaluator.require(TENANT, IamAction.TENANT_MEMBER_UPDATE);
        jdbc.update("UPDATE iam_tenant_member SET version=version+1 WHERE id=9999");
        assertNotEquals(before.version(), evaluator.evaluateForExecution(TENANT, true).version());
        // 仅完整版本依赖该表。成员操作仍逐次核对开通，不能复用先前的拥有者权限。
        jdbc.execute("DROP TABLE iam_menu");
        evaluator.require(TENANT, IamAction.TENANT_MEMBER_UPDATE);
        var scopes = com.ingot.cloud.iam.infrastructure.persistence.IamMybatisTestAccess.resourceAccess(dataSource);
        assertTrue(scopes.memberRead(TENANT, IamAction.TENANT_MEMBER_UPDATE).coversAll());
        assertThrows(BizException.class, () -> evaluator.evaluate(TENANT));
        jdbc.update("UPDATE iam_tenant_app_entitlement SET enabled=FALSE WHERE tenant_id=10");
        assertThrows(BizException.class, () -> scopes.memberRead(TENANT, IamAction.TENANT_MEMBER_UPDATE));
        assertThrows(BizException.class, () -> evaluator.require(TENANT, IamAction.TENANT_MEMBER_UPDATE));
        assertFalse(evaluator.tenantMemberPermissions(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_UPDATE));
    }

    @Test
    void ownerDynamicallyGetsFutureActionsWithoutRoleAssignmentAndWithoutAudience() {
        entitleTenantApplication();
        jdbc.update("UPDATE iam_tenant SET owner_member_id=101 WHERE id=10");
        jdbc.update("DELETE FROM iam_role_assignment WHERE domain='TENANT'");
        jdbc.update("DELETE FROM iam_app_audience WHERE tenant_id=10");
        var first=evaluator.evaluate(TENANT);
        assertTrue(first.tenantOwner());assertFalse(first.platformAdministrator());
        assertTrue(first.scope(IamAction.VALUE_TENANT_MEMBER_STATUS).clauses().getFirst().all());
        jdbc.update("INSERT INTO iam_action(id,application_id,resource_id,code,name,enabled) VALUES(140,2,6,?,'新操作',TRUE)",IamAction.VALUE_TENANT_MEMBER_UPDATE);
        var next=evaluator.evaluate(TENANT);
        assertTrue(next.actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_UPDATE));
        assertNotEquals(first.version(),next.version());
        var sources=evaluator.decisionSources(TENANT,"140");
        assertEquals(1,sources.size());assertNull(sources.getFirst().assignmentId());assertNull(sources.getFirst().roleRevisionRef());
        jdbc.update("UPDATE iam_tenant_app_entitlement SET enabled=FALSE WHERE tenant_id=10");
        assertTrue(evaluator.evaluate(TENANT).actionCodes().isEmpty());
    }

    @Test
    void ownerTransferChangesDynamicPrivilegeAndPreservesOrdinaryAssignments() {
        entitleTenantApplication();jdbc.update("UPDATE iam_tenant SET owner_member_id=101 WHERE id=10");
        jdbc.update("INSERT INTO iam_account(id,enabled) VALUES(2,TRUE)");
        jdbc.update("INSERT INTO iam_tenant_member(id,tenant_id,account_id,status) VALUES(102,10,2,'ACTIVE')");
        var target=new AuthorizationContext(AuthorizationDomain.TENANT,"10","2","102");
        assertTrue(evaluator.evaluate(TENANT).tenantOwner());
        jdbc.update("UPDATE iam_tenant SET owner_member_id=102,version=version+1 WHERE id=10");
        assertFalse(evaluator.evaluate(TENANT).tenantOwner());assertTrue(evaluator.evaluate(target).tenantOwner());
        assertTrue(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM iam_role_assignment WHERE id=42 AND revision_id=32",Integer.class));
    }

    @Test
    void sharedCurrentHeadChangesBothTenantsWithoutRewritingAssignments() {
        entitleTenantApplication();
        jdbc.update("INSERT INTO iam_tenant(id,owner_member_id) VALUES(20,9999)");
        jdbc.update("INSERT INTO iam_tenant_member(id,tenant_id,account_id,status) VALUES(201,20,1,'ACTIVE')");
        jdbc.update("INSERT INTO iam_tenant_app_entitlement(tenant_id,application_id,enabled) VALUES(20,2,TRUE)");
        jdbc.update("INSERT INTO iam_app_audience(tenant_id,application_id,enabled,audience_kind) VALUES(20,2,TRUE,'ALL')");
        jdbc.update("INSERT INTO iam_role_assignment(id,domain,tenant_id,subject_type,tenant_member_id,revision_id,status,valid_from,scope_bindings) VALUES(43,'TENANT',20,'MEMBER',201,32,'ACTIVE',TIMESTAMP '2000-01-01 00:00:00','{}')");
        jdbc.update("INSERT INTO iam_action(id,application_id,resource_id,code,name,enabled) VALUES(140,2,6,?,'新操作',TRUE)",IamAction.VALUE_TENANT_MEMBER_UPDATE);
        jdbc.update("INSERT INTO iam_role_revision(id,role_id,kind) VALUES(33,22,'SHARED')");
        jdbc.update("INSERT INTO iam_role_grant VALUES(33,140,'[{\"kind\":\"ALL\"}]')");
        jdbc.update("UPDATE iam_role_definition SET current_revision_id=33,version=version+1 WHERE id=22");
        assertTrue(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_UPDATE));
        assertFalse(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));
        assertTrue(evaluator.evaluate(new AuthorizationContext(AuthorizationDomain.TENANT,"20","1","201")).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_UPDATE));
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM iam_role_assignment WHERE id IN(42,43) AND revision_id=32 AND role_id=22",Integer.class));
    }

    @Test
    void missingNewResourceBindingClosesOnlyItsContributionUntilConfigured() {
        entitleTenantApplication();
        jdbc.update("INSERT INTO iam_resource(id,application_id,name,enabled) VALUES(7,2,'新资源',TRUE)");
        jdbc.update("INSERT INTO iam_action(id,application_id,resource_id,code,name,enabled) VALUES(140,2,7,?,'新操作',TRUE)",IamAction.VALUE_TENANT_MEMBER_UPDATE);
        jdbc.update("INSERT INTO iam_role_grant VALUES(32,140,'[{\"kind\":\"OBJECT_SET\",\"parameterKey\":\"new-objects\"}]')");
        jdbc.update("INSERT INTO iam_role_parameter VALUES(32,'new-objects','OBJECTS',7)");
        assertTrue(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));
        assertFalse(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_UPDATE));
        jdbc.update("UPDATE iam_role_assignment SET scope_bindings='{\"new-objects\":{\"kind\":\"OBJECTS\",\"ids\":[\"701\"]}}' WHERE id=42");
        assertTrue(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_UPDATE));
        assertEquals(List.of("701"),evaluator.evaluate(TENANT).scope(IamAction.VALUE_TENANT_MEMBER_UPDATE).clauses().getFirst().objectIds());
    }

    @Test
    void explicitFileGrantVersionTracksAssignmentReplacementAndUpdates() {
        jdbc.update("UPDATE iam_role_assignment SET subject_type='MEMBER',platform_member_id=1001,platform_group_id=NULL WHERE id=41");
        var initial = evaluator.explicitPlatformGrants(PLATFORM);
        assertTrue(initial.actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
        assertEquals(initial.version(), evaluator.explicitPlatformGrants(PLATFORM).version());

        jdbc.update("UPDATE iam_role_assignment SET version=version+1 WHERE id=41");
        var updated = evaluator.explicitPlatformGrants(PLATFORM);
        assertEquals(initial.actionCodes(), updated.actionCodes());
        assertNotEquals(initial.version(), updated.version());

        jdbc.update("UPDATE iam_role_assignment SET id=1041 WHERE id=41");
        var replaced = evaluator.explicitPlatformGrants(PLATFORM);
        assertEquals(updated.actionCodes(), replaced.actionCodes());
        assertNotEquals(updated.version(), replaced.version());
    }

    @Test
    void explicitFileGrantsExcludeGroupsSystemAndRevokedRoles() {
        assertTrue(evaluator.explicitPlatformGrants(PLATFORM).actionCodes().isEmpty());
        jdbc.update("UPDATE iam_role_assignment SET subject_type='MEMBER',platform_member_id=1001,platform_group_id=NULL WHERE id=41");
        assertTrue(evaluator.explicitPlatformGrants(PLATFORM).actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
        jdbc.update("INSERT INTO iam_assignment_provenance VALUES(41,1001,TRUE)");
        jdbc.update("INSERT INTO iam_authorization_audit VALUES('PLATFORM','assignment','41',1001)");
        assertTrue(evaluator.explicitPlatformGrants(PLATFORM).actionCodes().isEmpty());
        jdbc.update("DELETE FROM iam_authorization_audit");
        assertTrue(evaluator.explicitPlatformGrants(PLATFORM).actionCodes().isEmpty());
        jdbc.update("DELETE FROM iam_assignment_provenance");
        jdbc.update("UPDATE iam_role_assignment SET valid_until=TIMESTAMP '2001-01-01 00:00:00' WHERE id=41");
        assertTrue(evaluator.explicitPlatformGrants(PLATFORM).actionCodes().isEmpty());
        jdbc.update("UPDATE iam_role_assignment SET valid_until=NULL,delegation_grant_id=100 WHERE id=41");
        assertTrue(evaluator.explicitPlatformGrants(PLATFORM).actionCodes().isEmpty());
        jdbc.update("UPDATE iam_role_assignment SET delegation_grant_id=NULL,status='REVOKED' WHERE id=41");
        assertTrue(evaluator.explicitPlatformGrants(PLATFORM).actionCodes().isEmpty());
        jdbc.update("UPDATE iam_role_assignment SET status='ACTIVE',revision_kind='SYSTEM' WHERE id=41");
        assertTrue(evaluator.explicitPlatformGrants(PLATFORM).actionCodes().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> evaluator.explicitPlatformGrants(TENANT));
    }

    @Test
    @SuppressWarnings("unchecked")
    void passwordChangeSuppressesHotBusinessPermissionsAndAdministratorInBothDomains() {
        systemRole();
        jdbc.update("UPDATE iam_role_assignment SET subject_type='MEMBER',platform_member_id=1001,platform_group_id=NULL WHERE id=41");
        var hot = evaluator.evaluate(PLATFORM);
        assertTrue(hot.platformAdministrator());
        LayeredCache<String, AuthorizationView> cache = org.mockito.Mockito.mock(LayeredCache.class);
        org.mockito.Mockito.when(cache.get(org.mockito.ArgumentMatchers.anyString())).thenReturn(hot);
        var cached = com.ingot.cloud.iam.infrastructure.persistence.IamMybatisTestAccess.evaluator(dataSource, cache);
        jdbc.update("UPDATE iam_account SET must_change_password=TRUE WHERE id=1");
        assertTrue(cached.evaluate(PLATFORM).actionCodes().isEmpty());
        org.mockito.Mockito.verify(cache, org.mockito.Mockito.never()).get(org.mockito.ArgumentMatchers.anyString());
        assertTrue(evaluator.evaluateForExecution(TENANT, true).actionCodes().isEmpty());
        var denied = assertThrows(BizException.class, () -> evaluator.scope(TENANT, IamAction.TENANT_MEMBER_UPDATE));
        assertEquals(IamReasonCode.PASSWORD_CHANGE_REQUIRED.getCode(), denied.getCode());
        assertTrue(evaluator.tenantMemberPermissions(TENANT).actionCodes().isEmpty());
        assertFalse(evaluator.platformAdministrator(PLATFORM));
        var failure = assertThrows(BizException.class, () -> evaluator.admit(PLATFORM, IamAction.PLATFORM_TENANT_CREATE));
        assertEquals(IamReasonCode.PASSWORD_CHANGE_REQUIRED.getCode(), failure.getCode());
        jdbc.update("UPDATE iam_account SET must_change_password=FALSE WHERE id=1");
        assertEquals(hot.actionCodes(), evaluator.evaluate(PLATFORM).actionCodes());
    }

    @Test
    void validOwnedDelegationProvidesOnlyRestrictedAssignmentEntry() {
        jdbc.update("DELETE FROM iam_role_assignment WHERE domain='PLATFORM'");
        jdbc.update("INSERT INTO iam_delegation_grant(id,status,domain,platform_administrator_id,version)"
                + " VALUES (70,'ACTIVE','PLATFORM',1001,0)");
        var view = evaluator.evaluate(PLATFORM);
        assertTrue(view.actionCodes().contains(IamAction.PLATFORM_ASSIGNMENT_READ.getCode()));
        assertTrue(view.actionCodes().contains(IamAction.PLATFORM_ASSIGNMENT_CREATE.getCode()));
        assertTrue(view.actionCodes().contains(IamAction.PLATFORM_ASSIGNMENT_UPDATE.getCode()));
        assertTrue(view.actionCodes().contains(IamAction.PLATFORM_ASSIGNMENT_DELETE.getCode()));
        assertTrue(view.governedCodes().isEmpty());
        assertFalse(view.actionCodes().contains(IamAction.PLATFORM_ROLE_CREATE.getCode()));
        assertFalse(view.actionCodes().contains(IamAction.PLATFORM_DELEGATION_CREATE.getCode()));
        assertFalse(view.actionCodes().contains(IamAction.PLATFORM_AUTHORIZATION_DIAGNOSE.getCode()));
        assertFalse(view.actionCodes().contains(IamAction.PLATFORM_TENANT_CREATE.getCode()));
        assertTrue(view.scope(IamAction.PLATFORM_ASSIGNMENT_READ.getCode()).isEmpty());
        jdbc.update("UPDATE iam_delegation_grant SET status='REVOKED' WHERE id=70");
        assertFalse(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.PLATFORM_ASSIGNMENT_READ.getCode()));
    }

    @Test
    void delegatedEntryRespectsDisabledCatalog() {
        jdbc.update("DELETE FROM iam_role_assignment WHERE domain='PLATFORM'");
        jdbc.update("INSERT INTO iam_delegation_grant(id,status,domain,platform_administrator_id,version)"
                + " VALUES (70,'ACTIVE','PLATFORM',1001,0)");
        jdbc.update("UPDATE iam_action SET enabled=FALSE WHERE code=?", IamAction.PLATFORM_ASSIGNMENT_CREATE.getCode());
        assertFalse(
                evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.PLATFORM_ASSIGNMENT_CREATE.getCode()));
        assertTrue(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.PLATFORM_ASSIGNMENT_READ.getCode()));
        jdbc.update("UPDATE iam_resource SET enabled=FALSE WHERE id=5");
        assertTrue(evaluator.evaluate(PLATFORM).actionCodes().isEmpty());
        jdbc.update("UPDATE iam_resource SET enabled=TRUE WHERE id=5");
        jdbc.update("UPDATE iam_application SET enabled=FALSE WHERE id=1");
        assertTrue(evaluator.evaluate(PLATFORM).actionCodes().isEmpty());
    }

    @Test
    void delegationDoesNotNarrowExistingBusinessScopeOrGovernance() {
        jdbc.update("UPDATE iam_role_grant SET scopes='[{\"kind\":\"ALL\"}]' WHERE revision_id=31");
        var before = evaluator.evaluate(PLATFORM);
        jdbc.update("INSERT INTO iam_delegation_grant(id,status,domain,platform_administrator_id,version)"
                + " VALUES (71,'ACTIVE','PLATFORM',1001,0)");
        var after = evaluator.evaluate(PLATFORM);
        assertEquals(before.scope(IamAction.PLATFORM_TENANT_CREATE.getCode()),
                after.scope(IamAction.PLATFORM_TENANT_CREATE.getCode()));
        assertTrue(after.governedCodes().contains(IamAction.PLATFORM_TENANT_CREATE.getCode()));
        assertFalse(after.governedCodes().contains(IamAction.PLATFORM_ASSIGNMENT_CREATE.getCode()));
    }

    private void entitleTenantApplication() {
        jdbc.update("INSERT INTO iam_tenant_app_entitlement(tenant_id,application_id,enabled,valid_from,valid_until) VALUES (10,2,TRUE,NULL,NULL)");
        jdbc.update("INSERT INTO iam_app_audience(tenant_id,application_id,enabled,audience_kind) VALUES (10,2,TRUE,'ALL')");
    }

    /** 组织 10 的部门树为 700 → 710 → 720，成员 101 只任职最深的 720。 */
    private void departmentChainWithMemberAtLeaf() {
        jdbc.update("INSERT INTO iam_department(id,tenant_id,parent_id) VALUES (700,10,NULL),(710,10,700),(720,10,710)");
        jdbc.update("INSERT INTO iam_member_department VALUES (10,720,101)");
    }

    /**
     * 让平台组分配 41 来自委派 61：白名单含版本 31、接收人含成员 1001、上限覆盖操作 11。
     * @param validUntil 委派截止；null 表示不限期
     */
    private void platformDelegationOnPlatformAssignment(LocalDateTime validUntil) {
        jdbc.update(
                "INSERT INTO iam_delegation_grant(id,status,valid_from,valid_until) VALUES (61,'ACTIVE',TIMESTAMP '2000-01-01 00:00:00',?)",
                validUntil);
        jdbc.update("INSERT INTO iam_delegation_role_revision VALUES (61,31)");
        jdbc.update("INSERT INTO iam_delegation_recipient_member(delegation_id,tenant_id,platform_member_id,tenant_member_id) VALUES (61,NULL,1001,NULL)");
        jdbc.update("INSERT INTO iam_delegation_action_ceiling VALUES (61,11,'[]','{}')");
        jdbc.update("UPDATE iam_role_assignment SET delegation_grant_id=61 WHERE id=41");
    }

    /** 把租户成员 101 的直接分配换成组 502 的组主体分配。 */
    private void tenantGroupAssignmentOnly() {
        jdbc.update("UPDATE iam_role_assignment SET subject_type='GROUP',tenant_member_id=NULL,tenant_group_id=502"
                + " WHERE id=42");
    }

    @Test
    void historicalSelfGrantCannotSurviveThroughOwnDelegationOrGroup() {
        platformDelegationOnPlatformAssignment(null);
        assertTrue(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
        jdbc.update("UPDATE iam_delegation_grant SET platform_administrator_id=1001 WHERE id=61");
        assertFalse(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
        jdbc.update(
                "UPDATE iam_role_assignment SET subject_type='MEMBER',platform_member_id=1001,platform_group_id=NULL WHERE id=41");
        assertFalse(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
        jdbc.update("UPDATE iam_role_assignment SET delegation_grant_id=NULL WHERE id=41");
        assertTrue(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
    }

    @Test
    void addingAdministratorInvalidatesWholeDerivedGroupEvenWhenWhitelisted() {
        platformDelegationOnPlatformAssignment(null);
        jdbc.update("INSERT INTO iam_delegation_recipient_member(delegation_id,tenant_id,platform_member_id,tenant_member_id) VALUES(61,NULL,9999,NULL)");
        jdbc.update("INSERT INTO iam_platform_group_member VALUES(501,9999)");
        assertFalse(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
    }

    @Test
    void limitedModeRejectsLongGrantAndChecksElapsedDuration() {
        platformDelegationOnPlatformAssignment(null);
        jdbc.update(
                "UPDATE iam_delegation_grant SET assignment_duration_mode='LIMITED',max_assignment_duration_seconds=86400 WHERE id=61");
        assertFalse(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
        LocalDateTime from = LocalDateTime.now(ZoneOffset.UTC).minusHours(1);
        jdbc.update("UPDATE iam_role_assignment SET valid_from=?,valid_until=? WHERE id=41", from, from.plusHours(24));
        assertTrue(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
        jdbc.update("UPDATE iam_role_assignment SET valid_until=? WHERE id=41", from.plusHours(25));
        assertFalse(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
    }

    @Test
    void groupAssignmentExpandsToMember() {
        evaluator.require(PLATFORM, IamAction.PLATFORM_TENANT_CREATE);
        assertTrue(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
    }

    @Test
    void fieldSourcesDisappearAfterGroupRemovalRevocationExpiryAndInvalidDelegation() {
        var initial = evaluator.evaluate(PLATFORM).fieldSources();
        assertEquals(1, initial.size());
        assertEquals("41", initial.getFirst().assignmentId().toString());
        assertEquals("501", initial.getFirst().groupId().toString());
        jdbc.update("DELETE FROM iam_platform_group_member WHERE group_id=501 AND member_id=1001");
        assertTrue(evaluator.evaluate(PLATFORM).fieldSources().isEmpty());
        jdbc.update("INSERT INTO iam_platform_group_member VALUES (501,1001)");
        jdbc.update("UPDATE iam_role_assignment SET status='REVOKED' WHERE id=41");
        assertTrue(evaluator.evaluate(PLATFORM).fieldSources().isEmpty());
        jdbc.update(
                "UPDATE iam_role_assignment SET status='ACTIVE', valid_until=TIMESTAMP '2000-01-01 00:00:00' WHERE id=41");
        assertTrue(evaluator.evaluate(PLATFORM).fieldSources().isEmpty());
        jdbc.update("UPDATE iam_role_assignment SET valid_until=NULL WHERE id=41");
        platformDelegationOnPlatformAssignment(null);
        assertEquals(61L, evaluator.evaluate(PLATFORM).fieldSources().getFirst().delegationId());
        jdbc.update("UPDATE iam_delegation_grant SET status='REVOKED' WHERE id=61");
        assertTrue(evaluator.evaluate(PLATFORM).fieldSources().isEmpty());
    }

    @Test
    void tenantActionWithoutEntitlementIsDenied() {
        BizException failure = assertThrows(BizException.class,
                () -> evaluator.require(TENANT, IamAction.TENANT_MEMBER_STATUS));
        assertEquals(IamReasonCode.ACTION_DENIED.getCode(), failure.getCode());
        assertFalse(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));
    }

    @Test
    void tenantEntitlementAndAudienceAllowAction() {
        entitleTenantApplication();
        evaluator.require(TENANT, IamAction.TENANT_MEMBER_STATUS);
    }

    @Test
    void memberDepartmentsScopeIsBoundFromGrant() {
        entitleTenantApplication();
        jdbc.update("UPDATE iam_role_grant SET scopes=? WHERE revision_id=32",
                "[{\"kind\":\"MEMBER_DEPARTMENTS\",\"includeDescendants\":true}]");
        var view = evaluator.evaluate(TENANT);
        assertTrue(view.actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));
        assertTrue(view.scope(IamAction.VALUE_TENANT_MEMBER_STATUS)
            .clauses()
            .stream()
            .anyMatch(clause -> clause.memberDepartments() && clause.memberDepartmentDescendants()));
    }

    @Test
    void snapshotWithoutDeadlineUsesTheFullHotWindow() {
        Instant before = Instant.now();
        Instant expiresAt = evaluator.evaluate(PLATFORM).expiresAt();
        assertFalse(expiresAt.isBefore(before.plus(MAX_HOT_WINDOW)));
        assertTrue(expiresAt.isBefore(Instant.now().plus(MAX_HOT_WINDOW).plusSeconds(5)));
    }

    @Test
    void snapshotIsTruncatedToTheNearestAssignmentDeadline() {
        LocalDateTime deadline = LocalDateTime.now(ZoneOffset.UTC).plusSeconds(9);
        jdbc.update("UPDATE iam_role_assignment SET valid_until=? WHERE id=41", deadline);
        assertEquals(deadline.toInstant(ZoneOffset.UTC), evaluator.evaluate(PLATFORM).expiresAt());
    }

    @Test
    void snapshotIsTruncatedToTheNearestDelegationDeadline() {
        LocalDateTime deadline = LocalDateTime.now(ZoneOffset.UTC).plusSeconds(7);
        platformDelegationOnPlatformAssignment(deadline);
        var view = evaluator.evaluate(PLATFORM);
        assertTrue(view.actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
        assertEquals(deadline.toInstant(ZoneOffset.UTC), view.expiresAt());
    }

    @Test
    void snapshotIsTruncatedToTheNearestEntitlementDeadline() {
        LocalDateTime deadline = LocalDateTime.now(ZoneOffset.UTC).plusSeconds(11);
        jdbc.update("INSERT INTO iam_tenant_app_entitlement(tenant_id,application_id,enabled,valid_from,valid_until) VALUES (10,2,TRUE,NULL,?)", deadline);
        jdbc.update("INSERT INTO iam_app_audience(tenant_id,application_id,enabled,audience_kind) VALUES (10,2,TRUE,'ALL')");
        assertEquals(deadline.toInstant(ZoneOffset.UTC), evaluator.evaluate(TENANT).expiresAt());
    }

    @Test
    void unboundedEntitlementKeepsTheHotWindowDespiteABoundedSibling() {
        // 存在不限期开通时最近边界不成立，MIN 不能把不限期当成截止。
        jdbc.update("INSERT INTO iam_tenant_app_entitlement(tenant_id,application_id,enabled,valid_from,valid_until) VALUES (10,2,TRUE,NULL,?)",
                LocalDateTime.now(ZoneOffset.UTC).plusSeconds(11));
        jdbc.update("INSERT INTO iam_tenant_app_entitlement(tenant_id,application_id,enabled,valid_from,valid_until) VALUES (10,2,TRUE,NULL,NULL)");
        jdbc.update("INSERT INTO iam_app_audience(tenant_id,application_id,enabled,audience_kind) VALUES (10,2,TRUE,'ALL')");
        assertFalse(
                evaluator.evaluate(TENANT).expiresAt().isBefore(Instant.now().plus(MAX_HOT_WINDOW).minusSeconds(5)));
    }

    @Test
    void expiredCacheEntryIsDiscardedInsteadOfServedOrRenewed() {
        var cache = new RecordingCache(evaluator::evaluateRaw);
        var cached = com.ingot.cloud.iam.infrastructure.persistence.IamMybatisTestAccess.evaluator(dataSource, cache);
        cache.seed(AuthorizationEvaluator.cacheKey(PLATFORM),
                new AuthorizationView(List.of(IamAction.VALUE_PLATFORM_TENANT_READ), List.of(),
                        Map.of(), "stale", Instant.now().minusSeconds(1)));

        var view = cached.evaluate(PLATFORM);

        assertEquals(1, cache.loads());
        assertFalse(view.actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_READ));
        assertTrue(view.actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
        assertTrue(view.expiresAt().isAfter(Instant.now()));
    }

    @Test
    void allTenantActionsIgnoreTheHotSnapshot() {
        var cache = new RecordingCache(evaluator::evaluateRaw);
        var cached = com.ingot.cloud.iam.infrastructure.persistence.IamMybatisTestAccess.evaluator(dataSource, cache);
        cache.seed(AuthorizationEvaluator.cacheKey(TENANT),
                new AuthorizationView(
                        List.of(IamAction.VALUE_TENANT_FIELD_POLICY_READ, IamAction.VALUE_TENANT_MEMBER_STATUS), List.of(),
                        Map.of(), "stale", Instant.now().plus(MAX_HOT_WINDOW)));

        assertEquals(IamReasonCode.ACTION_DENIED.getCode(),assertThrows(BizException.class,() -> cached.require(TENANT, IamAction.TENANT_FIELD_POLICY_READ)).getCode());
        BizException failure = assertThrows(BizException.class,
                () -> cached.require(TENANT, IamAction.TENANT_MEMBER_STATUS));

        assertEquals(IamReasonCode.ACTION_DENIED.getCode(), failure.getCode());
        assertEquals(0, cache.loads());
    }

    @Test
    void groupFromAncestorDepartmentGrantsOnlyWhenDescendantsAreIncluded() {
        entitleTenantApplication();
        departmentChainWithMemberAtLeaf();
        tenantGroupAssignmentOnly();
        jdbc.update("INSERT INTO iam_tenant_group_department VALUES (10,502,700,FALSE)");

        assertFalse(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));

        jdbc.update("UPDATE iam_tenant_group_department SET include_descendants=TRUE WHERE group_id=502");

        assertTrue(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));
    }

    @Test
    void groupFromExactDepartmentGrantsWithoutDescendants() {
        entitleTenantApplication();
        departmentChainWithMemberAtLeaf();
        tenantGroupAssignmentOnly();
        jdbc.update("INSERT INTO iam_tenant_group_department VALUES (10,502,720,FALSE)");

        assertTrue(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));
    }

    @Test
    void leavingTheDepartmentRemovesTheDepartmentSourcedGroupGrant() {
        entitleTenantApplication();
        departmentChainWithMemberAtLeaf();
        tenantGroupAssignmentOnly();
        jdbc.update("INSERT INTO iam_tenant_group_department VALUES (10,502,700,TRUE)");
        assertTrue(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));

        jdbc.update("DELETE FROM iam_member_department WHERE tenant_id=10 AND member_id=101");

        assertFalse(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));
    }

    @Test
    void explicitGroupMemberStillGrantsWithoutAnyDepartmentSource() {
        entitleTenantApplication();
        tenantGroupAssignmentOnly();
        jdbc.update("INSERT INTO iam_tenant_group_member VALUES (10,502,101)");

        assertTrue(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));
    }

    @Test
    void audienceDepartmentReachesMembersOfDescendantDepartments() {
        departmentChainWithMemberAtLeaf();
        jdbc.update("INSERT INTO iam_tenant_app_entitlement(tenant_id,application_id,enabled,valid_from,valid_until) VALUES (10,2,TRUE,NULL,NULL)");
        jdbc.update("INSERT INTO iam_app_audience(tenant_id,application_id,enabled,audience_kind) VALUES (10,2,TRUE,'DEPARTMENT')");
        jdbc.update("INSERT INTO iam_audience_department VALUES (10,2,700,FALSE)");

        assertFalse(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));

        jdbc.update("UPDATE iam_audience_department SET include_descendants=TRUE");

        assertTrue(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));
    }

    @Test
    void audienceGroupAcceptsMembersJoiningThroughADepartment() {
        departmentChainWithMemberAtLeaf();
        jdbc.update("INSERT INTO iam_tenant_app_entitlement(tenant_id,application_id,enabled,valid_from,valid_until) VALUES (10,2,TRUE,NULL,NULL)");
        jdbc.update("INSERT INTO iam_app_audience(tenant_id,application_id,enabled,audience_kind) VALUES (10,2,TRUE,'GROUP')");
        jdbc.update("INSERT INTO iam_audience_group VALUES (10,2,503)");
        jdbc.update("INSERT INTO iam_tenant_group_department VALUES (10,503,710,TRUE)");

        assertTrue(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));
    }

    @Test
    void delegatedAssignmentStopsGrantingWhenTheRevisionLeavesTheWhitelist() {
        platformDelegationOnPlatformAssignment(null);
        assertTrue(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));

        jdbc.update("DELETE FROM iam_delegation_role_revision WHERE delegation_id=61 AND revision_id=31");

        assertFalse(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
    }

    @Test
    void delegatedAssignmentStopsGrantingWhenTheMemberLeavesTheRecipients() {
        platformDelegationOnPlatformAssignment(null);
        assertTrue(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));

        jdbc.update("DELETE FROM iam_delegation_recipient_member WHERE delegation_id=61");

        assertFalse(evaluator.evaluate(PLATFORM).actionCodes().contains(IamAction.VALUE_PLATFORM_TENANT_CREATE));
    }

    @Test
    void wideningTheGroupDoesNotBenefitMembersOutsideTheRecipients() {
        entitleTenantApplication();
        tenantGroupAssignmentOnly();
        jdbc.update("INSERT INTO iam_tenant_group_member VALUES (10,502,101)");
        jdbc.update(
                "INSERT INTO iam_delegation_grant(id,status,valid_from,valid_until) VALUES (62,'ACTIVE',TIMESTAMP '2000-01-01 00:00:00',NULL)");
        jdbc.update("INSERT INTO iam_delegation_role_revision VALUES (62,32)");
        jdbc.update("INSERT INTO iam_delegation_action_ceiling VALUES (62,12,'[]','{}')");
        jdbc.update("UPDATE iam_role_assignment SET delegation_grant_id=62 WHERE id=42");
        jdbc.update("UPDATE iam_delegation_grant SET domain='TENANT',tenant_id=10,assignment_duration_mode='LIMITED',max_assignment_duration_seconds=86400 WHERE id=62");
        jdbc.update("UPDATE iam_role_assignment SET valid_from=CURRENT_TIMESTAMP,valid_until=DATEADD('HOUR',1,CURRENT_TIMESTAMP) WHERE id=42");
        jdbc.update("INSERT INTO iam_delegation_role VALUES(62,22)");
        jdbc.update("INSERT INTO iam_delegation_resource_ceiling VALUES(62,6,'[]','{}')");

        // 组把成员拉了进来，但委派接收名单里没有他，求值不得放行。
        assertFalse(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));

        jdbc.update("INSERT INTO iam_delegation_recipient_member(delegation_id,tenant_id,platform_member_id,tenant_member_id) VALUES (62,10,NULL,101)");

        assertTrue(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));
    }

    @Test
    void recipientDepartmentReachesTheMemberOnlyWhenDescendantsAreIncluded() {
        entitleTenantApplication();
        departmentChainWithMemberAtLeaf();
        jdbc.update(
                "INSERT INTO iam_delegation_grant(id,status,valid_from,valid_until) VALUES (63,'ACTIVE',TIMESTAMP '2000-01-01 00:00:00',NULL)");
        jdbc.update("INSERT INTO iam_delegation_role_revision VALUES (63,32)");
        jdbc.update("INSERT INTO iam_delegation_action_ceiling VALUES (63,12,'[]','{}')");
        jdbc.update("INSERT INTO iam_delegation_recipient_department VALUES (63,10,700,FALSE)");
        jdbc.update("UPDATE iam_role_assignment SET delegation_grant_id=63 WHERE id=42");
        jdbc.update("UPDATE iam_delegation_grant SET domain='TENANT',tenant_id=10,assignment_duration_mode='LIMITED',max_assignment_duration_seconds=86400 WHERE id=63");
        jdbc.update("UPDATE iam_role_assignment SET valid_from=CURRENT_TIMESTAMP,valid_until=DATEADD('HOUR',1,CURRENT_TIMESTAMP) WHERE id=42");
        jdbc.update("INSERT INTO iam_delegation_role VALUES(63,22)");
        jdbc.update("INSERT INTO iam_delegation_resource_ceiling VALUES(63,6,'[]','{}')");

        assertFalse(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));

        jdbc.update("UPDATE iam_delegation_recipient_department SET include_descendants=TRUE WHERE delegation_id=63");

        assertTrue(evaluator.evaluate(TENANT).actionCodes().contains(IamAction.VALUE_TENANT_MEMBER_STATUS));
    }

    @Test
    void delegatedActionIsNotCountedAsGovernanceQualification() {
        assertTrue(evaluator.admit(PLATFORM, IamAction.PLATFORM_TENANT_CREATE).governed());

        platformDelegationOnPlatformAssignment(null);

        assertFalse(evaluator.admit(PLATFORM, IamAction.PLATFORM_TENANT_CREATE).governed());
    }

    /**
     * 记录加载次数的最小热缓存替身，行为对齐 L1 命中与 evict 后重载。
     */
    private static final class RecordingCache
            implements LayeredCache<String, AuthorizationView> {

        private final Map<String, AuthorizationView> entries = new LinkedHashMap<>();

        private final Function<String, AuthorizationView> loader;

        private int loads;

        private RecordingCache(Function<String, AuthorizationView> loader) {
            this.loader = loader;
        }

        private void seed(String key, AuthorizationView view) {
            entries.put(key, view);
        }

        private int loads() {
            return loads;
        }

        @Override
        public AuthorizationView get(String key) {
            return entries.computeIfAbsent(key, missing -> {
                loads++;
                return loader.apply(missing);
            });
        }

        @Override
        public void evict(String key) {
            entries.remove(key);
        }

        @Override
        public void evictAll() {
            entries.clear();
        }

        @Override
        public String name() {
            return "test-authorization";
        }

    }

    private void systemRole() {
        jdbc.update("UPDATE iam_role_definition SET code=?,kind='SYSTEM' WHERE id=21",
                com.ingot.framework.commons.constants.RoleConstants.ROLE_ADMIN_CODE);
        jdbc.update("UPDATE iam_role_revision SET kind='SYSTEM' WHERE id=31");
        jdbc.update("UPDATE iam_role_assignment SET revision_kind='SYSTEM' WHERE revision_id=31");
    }

    @Test
    void administratorVersionDependsOnStableCatalogValuesAcrossProcesses() {
        systemRole();
        jdbc.update("UPDATE iam_role_assignment SET subject_type='MEMBER',platform_member_id=1001,platform_group_id=NULL WHERE id=41");
        jdbc.update("UPDATE iam_action SET enabled=FALSE WHERE id>=100");
        int catalog = List.of(java.util.Objects.hash(11, 1, IamAction.VALUE_PLATFORM_TENANT_CREATE)).hashCode();
        String expected = "administrator:41:31:" + Integer.toUnsignedString(catalog);
        assertEquals(expected, evaluator.evaluateForExecution(PLATFORM, true).version());
        jdbc.update("UPDATE iam_action SET enabled=TRUE WHERE id=100");
        assertNotEquals(expected, evaluator.evaluateForExecution(PLATFORM, true).version());
    }

    @Test
    void systemAdministratorIncludesNewPlatformActionsAndRealSourcesButNeverTenantOperations() {
        systemRole();
        jdbc.update("INSERT INTO iam_role_assignment(id,domain,subject_type,platform_member_id,revision_id,status,valid_from,scope_bindings)"
                + " VALUES (901,'PLATFORM','MEMBER',1001,31,'ACTIVE',TIMESTAMP '2000-01-01 00:00:00','{}')");
        jdbc.update("UPDATE iam_role_assignment SET revision_kind='SYSTEM' WHERE id=901");
        var view = evaluator.evaluateForExecution(PLATFORM, true);
        assertTrue(view.platformAdministrator());
        assertTrue(view.scope(IamAction.PLATFORM_TENANT_CREATE.getCode()).clauses().getFirst().all());
        String newAction = "iam-ops:incident:read";
        jdbc.update("INSERT INTO iam_application(id,domain,enabled) VALUES (3,'PLATFORM',TRUE)");
        jdbc.update("INSERT INTO iam_resource(id,enabled,application_id) VALUES (9,TRUE,3)");
        jdbc.update("INSERT INTO iam_action(id,application_id,code,enabled,resource_id) VALUES (901,3,?,TRUE,9)", newAction);
        view = evaluator.evaluateForExecution(PLATFORM, true);
        assertTrue(view.actionCodes().contains(newAction));
        assertTrue(view.scope(newAction).clauses().getFirst().all());
        assertEquals("901", evaluator.decisionSources(PLATFORM, "901").getFirst().assignmentId());
        assertFalse(view.actionCodes().contains(IamAction.TENANT_MEMBER_STATUS.getCode()));
        jdbc.update("UPDATE iam_action SET enabled=FALSE WHERE id=901");
        assertFalse(evaluator.evaluateForExecution(PLATFORM, true).actionCodes().contains(newAction));
        jdbc.update("UPDATE iam_role_assignment SET status='REVOKED' WHERE id=901");
        assertFalse(evaluator.evaluateForExecution(PLATFORM, true).platformAdministrator());
    }

    @Test
    void nameGroupsDelegationExpiredOrUnavailableAccountNeverProduceSystemPrivilege() {
        systemRole();
        assertFalse(evaluator.evaluateForExecution(PLATFORM, true).platformAdministrator()); // only group source
        assertFalse(evaluator.evaluateForExecution(PLATFORM, true).actionCodes().contains(IamAction.PLATFORM_TENANT_CREATE.getCode()));
        assertTrue(evaluator.decisionSources(PLATFORM, "11").isEmpty());
        jdbc.update("UPDATE iam_role_assignment SET subject_type='MEMBER',platform_member_id=1001,platform_group_id=NULL WHERE id=41");
        assertTrue(evaluator.platformAdministrator(PLATFORM));
        jdbc.update("UPDATE iam_role_assignment SET valid_until=TIMESTAMP '2001-01-01 00:00:00' WHERE id=41");
        assertFalse(evaluator.platformAdministrator(PLATFORM));
        jdbc.update("UPDATE iam_role_assignment SET valid_until=NULL,delegation_grant_id=1 WHERE id=41");
        assertFalse(evaluator.platformAdministrator(PLATFORM));
        jdbc.update("UPDATE iam_role_assignment SET delegation_grant_id=NULL WHERE id=41");
        jdbc.update("INSERT INTO fw_security_account_lock_state VALUES (1,'0',TRUE,NULL,NULL)");
        assertFalse(evaluator.platformAdministrator(PLATFORM));
        jdbc.update("UPDATE fw_security_account_lock_state SET locked=FALSE,pending_auto_lock_id='pending'");
        assertFalse(evaluator.platformAdministrator(PLATFORM));
        jdbc.update("DELETE FROM fw_security_account_lock_state");
        jdbc.update("UPDATE iam_account SET enabled=FALSE WHERE id=1");
        assertFalse(evaluator.platformAdministrator(PLATFORM));
        assertFalse(evaluator.platformAdministrator(TENANT));
    }

    @Test
    void lastPermanentAdministratorMutationRollsBackInsideAuthorizationLock() {
        systemRole();
        jdbc.update("UPDATE iam_role_assignment SET subject_type='MEMBER',platform_member_id=1001,platform_group_id=NULL WHERE id=41");
        var mapper = com.ingot.cloud.iam.infrastructure.persistence.IamMybatisTestAccess.mapper(dataSource,
                com.ingot.cloud.iam.infrastructure.persistence.mapper.IamRoleAssignmentMapper.class);
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        assertEquals(1, mapper.availablePermanentAdministrators(com.ingot.framework.commons.constants.RoleConstants.ROLE_ADMIN_CODE));
        var guard = new com.ingot.cloud.iam.application.authorization.PlatformAdministratorGuard(
                com.ingot.cloud.iam.infrastructure.persistence.IamMybatisTestAccess.assignments(dataSource),
                new com.ingot.cloud.iam.application.authorization.snapshot.AuthorizationChangeNotifier(event -> { }));
        assertThrows(BizException.class, () -> tx.executeWithoutResult(status -> {
            mapper.lockPlatformAuthorization();
            jdbc.update("UPDATE iam_role_assignment SET status='REVOKED' WHERE id=41");
            guard.requireAvailable();
        }));
        assertTrue(evaluator.platformAdministrator(PLATFORM));
    }
}
