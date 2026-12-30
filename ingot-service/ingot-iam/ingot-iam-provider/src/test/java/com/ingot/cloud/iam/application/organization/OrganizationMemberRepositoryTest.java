package com.ingot.cloud.iam.application.organization;

import com.ingot.cloud.iam.domain.authorization.ObjectScope;
import com.ingot.cloud.iam.domain.authorization.ObjectScopeClause;
import com.ingot.cloud.iam.infrastructure.persistence.DepartmentQueryRepository;
import com.ingot.cloud.iam.infrastructure.persistence.IamMybatisTestAccess;
import com.ingot.cloud.iam.infrastructure.persistence.MemberPickerBranch;
import com.ingot.cloud.iam.infrastructure.persistence.MemberRepository;
import com.ingot.cloud.iam.infrastructure.persistence.OrganizationMemberRepository;
import com.ingot.cloud.iam.infrastructure.persistence.TenantAuthorizationOptionSql;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamDepartmentMapper;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamMemberDepartmentMapper;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamTenantMemberMapper;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamTenantMemberMapper.GroupSourcePlan;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.TenantAdministrationMapper;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <p>验证组织成员候选及部门导航在SQL分页前按租户、对象范围和分支过滤。</p>
 * @author jy
 * @since 1.0.0
 */
class OrganizationMemberRepositoryTest {
    private IamTenantMemberMapper memberMapper;
    private OrganizationMemberRepository members;
    private DepartmentQueryRepository departments;
    private MemberRepository memberQueries;
    private JdbcTemplate jdbc;
    private TenantAdministrationMapper live;
    @BeforeEach
    void database() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE iam_account(id BIGINT PRIMARY KEY,enabled BOOLEAN,deleted_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE iam_tenant_member(id BIGINT PRIMARY KEY,tenant_id BIGINT,account_id BIGINT,display_name VARCHAR(64),avatar VARCHAR(512),phone VARCHAR(32),email VARCHAR(64),status VARCHAR(16))");
        jdbc.execute("CREATE TABLE iam_member_department(tenant_id BIGINT,member_id BIGINT,department_id BIGINT,is_primary BOOLEAN)");
        jdbc.execute("CREATE TABLE iam_tenant_group_member(tenant_id BIGINT,group_id BIGINT,member_id BIGINT)");
        jdbc.execute("CREATE TABLE iam_tenant_group_department(tenant_id BIGINT,group_id BIGINT,department_id BIGINT,include_descendants BOOLEAN)");
        jdbc.execute("CREATE TABLE iam_department(id BIGINT PRIMARY KEY,tenant_id BIGINT,parent_id BIGINT,name VARCHAR(64),sort_order INT,version BIGINT,created_at TIMESTAMP,updated_at TIMESTAMP)");
        jdbc.update("INSERT INTO iam_account VALUES(1,TRUE,NULL),(2,TRUE,NULL),(3,FALSE,NULL),(4,TRUE,NULL)");
        jdbc.update("INSERT INTO iam_tenant_member(id,tenant_id,account_id,display_name,status) VALUES(101,10,1,'张一','ACTIVE'),(102,10,2,'张二','SUSPENDED'),(103,10,3,'停用','ACTIVE'),(201,20,4,'跨租户','ACTIVE')");
        jdbc.update("INSERT INTO iam_department(id,tenant_id,parent_id,name,sort_order,version) VALUES(1,10,NULL,'组织',0,0),(11,10,1,'研发',1,0),(12,10,11,'小组',1,0),(21,20,NULL,'别的组织',0,0)");
        jdbc.update("INSERT INTO iam_member_department VALUES(10,101,11,TRUE),(10,101,12,FALSE),(10,102,11,TRUE),(20,201,21,TRUE)");
        jdbc.update("INSERT INTO iam_tenant_group_member VALUES(10,31,101),(10,31,102),(20,31,201)");
        memberMapper=IamMybatisTestAccess.mapper(source,IamTenantMemberMapper.class);
        members=new OrganizationMemberRepository(memberMapper);
        memberQueries=IamMybatisTestAccess.memberQueries(source);
        live=IamMybatisTestAccess.mapper(source,TenantAdministrationMapper.class);
        departments=new DepartmentQueryRepository(IamMybatisTestAccess.mapper(source,IamDepartmentMapper.class),IamMybatisTestAccess.mapper(source,IamMemberDepartmentMapper.class),memberMapper);
    }
    @Test
    void sourceNamesAreRestrictedByTenantAndDepartmentReadScopeInTheQuery() {
        var requested = List.of(id(11), id(12), id(21));
        var scope = ObjectScope.of(List.of(new ObjectScopeClause(Set.of(id(12), id(21)), List.of())));
        assertEquals(Map.of(id(12), "小组"), departments.names(10, requested, scope));
        assertTrue(departments.names(10, requested, ObjectScope.none()).isEmpty());
        assertEquals(Map.of(id(11), "研发", id(12), "小组"), departments.names(10, requested));
    }

    @Test
    void activeCandidatesAndKnownSelectedHaveSeparateAvailabilityRules() {
        jdbc.update("UPDATE iam_tenant_member SET avatar='ingot/member/avatar.png' WHERE id=101");
        assertEquals("ingot/member/avatar.png", members.page(10,ObjectScope.all(),null,null,List.of(),1,20)
                .getRecords().getFirst().getAvatar());
        assertEquals(1,members.page(10,ObjectScope.all(),null,null,List.of(),1,20).getTotal());
        assertEquals(1,members.page(10,ObjectScope.all(),null,null,List.of(id(102)),1,20).getTotal());
        assertEquals(0,members.page(10,ObjectScope.all(),null,null,List.of(id(103),id(201)),1,20).getTotal());
    }
    @Test
    void branchAndScopeApplyBeforePaginationWhileSearchIsOrganizationWide() {
        var none=ObjectScope.of(List.of(new ObjectScopeClause(Set.of(id(102)),List.of())));
        assertEquals(0,members.page(10,none,11L,null,List.of(),1,1).getTotal());
        assertEquals(1,members.page(10,ObjectScope.all(),12L,null,List.of(),1,1).getTotal());
        assertEquals(1,members.page(10,ObjectScope.all(),99L,"张",List.of(),1,1).getTotal());
    }
    @Test
    void boundGroupMembersArePagedWithinTenantAndMemberScope() {
        assertEquals(2,members.page(10,ObjectScope.all(),null,null,List.of(),1,1,31L).getTotal());
        var onlySuspended=ObjectScope.of(List.of(new ObjectScopeClause(Set.of(id(102)),List.of())));
        var result=members.page(10,onlySuspended,null,null,List.of(),1,20,31L);
        assertEquals(List.of(id(102)),result.getRecords().stream().map(row->row.getId()).toList());
        assertEquals(0,members.page(10,ObjectScope.all(),null,null,List.of(),1,20,32L).getTotal());
    }
    @Test
    void departmentFilterIntersectsDelegatedRecipientsBeforeCountAndPage() {
        jdbc.execute("CREATE TABLE iam_delegation_recipient_department(tenant_id BIGINT,delegation_id BIGINT,department_id BIGINT,include_descendants BOOLEAN)");
        jdbc.execute("CREATE TABLE iam_delegation_recipient_member(tenant_id BIGINT,delegation_id BIGINT,tenant_member_id BIGINT,domain VARCHAR(16))");
        jdbc.update("INSERT INTO iam_tenant_member(id,tenant_id,account_id,display_name,status) VALUES(104,10,4,'接收人','ACTIVE'),(105,10,1,'非接收人','ACTIVE')");
        jdbc.update("INSERT INTO iam_member_department VALUES(10,104,12,TRUE),(10,105,12,TRUE)");
        jdbc.update("INSERT INTO iam_delegation_recipient_member VALUES(10,61,101,'TENANT'),(10,61,104,'TENANT'),(20,61,201,'TENANT')");
        var direct=new TenantAuthorizationOptionSql.Query(id(10),id(101),null,com.ingot.cloud.iam.domain.assignment.TenantAssignmentOptionKind.MEMBER,"%",List.of(),1,0,id(12));
        assertEquals(3,live.optionsCount(direct));
        var delegated=new TenantAuthorizationOptionSql.Query(id(10),id(101),id(61),com.ingot.cloud.iam.domain.assignment.TenantAssignmentOptionKind.MEMBER,"%",List.of(),1,0,id(12));
        assertEquals(1,live.optionsCount(delegated));
        assertEquals(List.of(id(104)),live.options(delegated).stream().map(TenantAuthorizationOptionSql.Option::id).toList());
    }
    @Test
    void organizationNameIsOnlyReadFromVisibleRoot() {
        assertEquals("组织",departments.navigationRoot(10,ObjectScope.all()).getName());
        var branchOnly=ObjectScope.of(List.of(new ObjectScopeClause(Set.of(id(12)),List.of())));
        assertNull(departments.navigationRoot(10,branchOnly));
        assertNull(departments.navigationRoot(10,ObjectScope.none()));
    }
    @Test
    void navigationOnlyReturnsVisibleBranchesAndDoesNotRevealHiddenAncestors() {
        assertEquals(List.of(id(11)),departments.navigation(10,ObjectScope.all(),null,1,20).getRecords().stream().map(row->row.getId()).toList());
        assertEquals(List.of(id(12)),departments.navigation(10,ObjectScope.all(),11L,1,20).getRecords().stream().map(row->row.getId()).toList());
        var partial=ObjectScope.of(List.of(new ObjectScopeClause(Set.of(id(12)),List.of())));
        assertEquals(List.of(id(12)),departments.navigation(10,partial,null,1,20).getRecords().stream().map(row->row.getId()).toList());
        assertEquals(0,departments.navigation(10,ObjectScope.none(),null,1,20).getTotal());
    }
    @Test
    void pickerRootUsesActualBindingsBeforePagingWithoutChangingLegacyLists() {
        jdbc.update("INSERT INTO iam_tenant_member(id,tenant_id,account_id,display_name,status) VALUES(104,10,1,'零任职','ACTIVE'),(105,10,1,'仅根','ACTIVE'),(106,10,1,'根及研发','ACTIVE'),(107,10,1,'仅研发','ACTIVE'),(108,10,1,'隐藏部门','ACTIVE'),(109,10,1,'子部门','ACTIVE'),(110,10,1,'本租户零任职','ACTIVE')");
        jdbc.update("INSERT INTO iam_member_department VALUES(10,105,1,TRUE),(10,106,1,TRUE),(10,106,11,FALSE),(10,107,11,TRUE),(10,108,99,TRUE),(10,109,12,TRUE),(20,110,21,TRUE)");
        var root=MemberPickerBranch.department(1,true);
        var first=members.page(10,ObjectScope.all(),null,null,List.of(),1,1,null,root);
        assertEquals(4,first.getTotal());
        assertEquals(List.of(id(104)),first.getRecords().stream().map(row->row.getId()).toList());
        assertEquals(List.of(id(104),id(105),id(106),id(110)),members.page(10,ObjectScope.all(),null,null,List.of(),1,20,null,root).getRecords().stream().map(row->row.getId()).toList());
        assertEquals(List.of(id(101),id(106),id(107)),members.page(10,ObjectScope.all(),null,null,List.of(),1,20,null,MemberPickerBranch.department(11,false)).getRecords().stream().map(row->row.getId()).toList());
        assertEquals(Set.of(id(104),id(110)),members.unassigned(10,List.of(id(104),id(105),id(106),id(108),id(110),id(201))));
        var compound=ObjectScope.of(List.of(new ObjectScopeClause(Set.of(id(104)),List.of(Set.of(id(11))))));
        assertTrue(members.unassigned(10,List.of(id(104)),compound).isEmpty());
        var onlyHidden=ObjectScope.of(List.of(new ObjectScopeClause(Set.of(id(108)),List.of())));
        assertEquals(0,members.page(10,onlyHidden,null,null,List.of(),1,20,null,root).getTotal());
        assertEquals(0,members.page(10,ObjectScope.all(),null,null,List.of(),1,20,null,MemberPickerBranch.none()).getTotal());
        assertEquals(8,members.page(10,ObjectScope.all(),null,null,List.of(),1,20).getTotal());
    }
    @Test
    void delegatedPickerRootCannotBroadenRecipientsOrIncludeTheActor() {
        jdbc.execute("CREATE TABLE iam_delegation_recipient_department(tenant_id BIGINT,delegation_id BIGINT,department_id BIGINT,include_descendants BOOLEAN)");
        jdbc.execute("CREATE TABLE iam_delegation_recipient_member(tenant_id BIGINT,delegation_id BIGINT,tenant_member_id BIGINT,domain VARCHAR(16))");
        jdbc.update("INSERT INTO iam_tenant_member(id,tenant_id,account_id,display_name,status) VALUES(104,10,1,'可接收零任职','ACTIVE'),(105,10,1,'不可接收零任职','ACTIVE'),(106,10,1,'可接收根及研发','ACTIVE')");
        jdbc.update("INSERT INTO iam_member_department VALUES(10,106,1,TRUE),(10,106,11,FALSE)");
        jdbc.update("INSERT INTO iam_delegation_recipient_member VALUES(10,61,101,'TENANT'),(10,61,104,'TENANT'),(10,61,106,'TENANT')");
        var root=MemberPickerBranch.department(1,true);
        var delegated=new TenantAuthorizationOptionSql.Query(id(10),id(104),id(61),com.ingot.cloud.iam.domain.assignment.TenantAssignmentOptionKind.MEMBER,"%",List.of(),1,0,null,root);
        assertEquals(1,live.optionsCount(delegated));
        assertEquals(List.of(id(106)),live.options(delegated).stream().map(TenantAuthorizationOptionSql.Option::id).toList());
        var search=new TenantAuthorizationOptionSql.Query(id(10),id(104),id(61),com.ingot.cloud.iam.domain.assignment.TenantAssignmentOptionKind.MEMBER,"%",List.of(),20,0,null,MemberPickerBranch.all());
        assertEquals(List.of(id(101),id(106)),live.options(search).stream().map(TenantAuthorizationOptionSql.Option::id).toList());
    }
    @Test
    void boundMetadataRetainsRemovedMembersButStillEnforcesCompleteSqlScope() {
        jdbc.update("UPDATE iam_tenant_member SET status='REMOVED' WHERE id=101");
        var ids=List.of(id(101),id(102),id(201));
        assertEquals(Set.of(id(102)),memberQueries.visibleTenantIds(10,ids,ObjectScope.all()));
        var byDepartment=ObjectScope.of(List.of(new ObjectScopeClause(Set.of(),List.of(Set.of(id(11))))));
        assertEquals(Set.of(id(101),id(102)),memberQueries.visibleTenantIds(10,ids,byDepartment,true));
        var intersection=ObjectScope.of(List.of(new ObjectScopeClause(Set.of(id(101)),List.of(Set.of(id(11)),Set.of(id(99))))));
        assertTrue(memberQueries.visibleTenantIds(10,ids,intersection,true).isEmpty());
    }

    @Test
    void effectiveMembersFollowDepartmentAssignmentAndIncludeDescendants() {
        jdbc.update("INSERT INTO iam_tenant_member(id,tenant_id,account_id,display_name,status) VALUES(104,10,4,'子部门','ACTIVE')");
        jdbc.update("INSERT INTO iam_member_department VALUES(10,104,12,TRUE)");
        jdbc.update("INSERT INTO iam_tenant_group_department VALUES(10,41,11,FALSE)");
        var onlyDirectDept = members.pageEffective(10, ObjectScope.all(), null, 41, 1, 20);
        assertEquals(List.of(id(101), id(102)), onlyDirectDept.getRecords().stream().map(row -> row.getId()).toList());
        assertEquals(2, onlyDirectDept.getTotal());

        jdbc.update("UPDATE iam_tenant_group_department SET include_descendants=TRUE WHERE group_id=41");
        var withChild = members.pageEffective(10, ObjectScope.all(), null, 41, 1, 20);
        assertEquals(List.of(id(101), id(102), id(104)), withChild.getRecords().stream().map(row -> row.getId()).toList());

        jdbc.update("DELETE FROM iam_member_department WHERE tenant_id=10 AND member_id=104");
        jdbc.update("INSERT INTO iam_member_department VALUES(10,104,11,TRUE)");
        var afterMove = members.pageEffective(10, ObjectScope.all(), "子", 41, 1, 20);
        assertEquals(List.of(id(104)), afterMove.getRecords().stream().map(row -> row.getId()).toList());
        assertEquals(0, members.page(10, ObjectScope.all(), null, null, List.of(), 1, 20, 41L).getRecords().size());
        assertEquals(2, members.page(10, ObjectScope.all(), null, null, List.of(), 1, 20, 31L).getTotal());
    }

    @Test
    void effectiveMemberCountAndPageShareScopeSearchAndTenant() {
        // 101 同时命中直接绑定和两级部门。另一个租户也有同号组。
        jdbc.update("INSERT INTO iam_tenant_group_department VALUES(10,31,11,TRUE)");
        jdbc.update("UPDATE iam_tenant_member SET display_name='张%_!' WHERE id=102");
        assertEquals(2, members.countEffective(10, ObjectScope.all(), 31));
        var last = members.pageEffective(10, ObjectScope.all(), " ", 31, 2, 1);
        assertEquals(2, last.getTotal());
        assertEquals(List.of(id(102)), last.getRecords().stream().map(row -> row.getId()).toList());
        var overflow = members.pageEffective(10, ObjectScope.all(), null, 31, Integer.MAX_VALUE, 20);
        assertEquals(2, overflow.getTotal());
        assertTrue(overflow.getRecords().isEmpty());
        var empty = members.pageEffective(10, ObjectScope.all(), null, 999, 1, 20);
        assertEquals(0, empty.getTotal());
        assertTrue(empty.getRecords().isEmpty());
        var second = members.pageEffective(10, ObjectScope.all(), "张", 31, 2, 1);
        assertEquals(2, second.getTotal());
        assertEquals(List.of(id(102)), second.getRecords().stream().map(row -> row.getId()).toList());
        var onlyFirst = ObjectScope.of(List.of(new ObjectScopeClause(Set.of(id(101)), List.of())));
        assertEquals(1, members.countEffective(10, onlyFirst, 31));
        assertEquals(id(101), members.pageEffective(10, onlyFirst, null, 31, 1, 1).getRecords().getFirst().getId());
        assertEquals(0, members.pageEffective(10, onlyFirst, "%_!", 31, 1, 1).getTotal());
        assertEquals(0, members.countEffective(10, ObjectScope.none(), 31));
        assertEquals(0, members.pageEffective(10, ObjectScope.none(), null, 31, 1, 20).getTotal());
        var byDepartment = ObjectScope.of(List.of(new ObjectScopeClause(Set.of(), List.of(Set.of(id(12))))));
        var restricted = members.pageEffective(10, byDepartment, "张", 31, 1, 1);
        assertEquals(1, restricted.getTotal());
        assertEquals(id(101), restricted.getRecords().getFirst().getId());
        var pastLast = members.pageEffective(10, ObjectScope.all(), "%_!", 31, 2, 1);
        assertEquals(1, pastLast.getTotal());
        assertTrue(pastLast.getRecords().isEmpty());
        assertEquals(1, members.countEffective(20, ObjectScope.all(), 31));
        assertEquals(id(201), members.pageEffective(20, ObjectScope.all(), null, 31, 1, 20)
                .getRecords().getFirst().getId());
    }

    @Test
    void multipleRulesUseTheCurrentSourcesWithoutExpandingTheReadScope() {
        jdbc.update("INSERT INTO iam_tenant_group_department VALUES(10,31,11,TRUE),(20,31,21,FALSE)");
        assertEquals(new GroupSourcePlan(false, false), memberMapper.groupSourcePlan(10, 31, 4095));
        jdbc.update("INSERT INTO iam_tenant_group_department VALUES(10,31,12,FALSE)");
        assertEquals(new GroupSourcePlan(false, true), memberMapper.groupSourcePlan(10, 31, 4095));
        jdbc.update("INSERT INTO iam_tenant_member(id,tenant_id,account_id,display_name,status) "
                + "SELECT 10000+x,10,10000+x,'outside','ACTIVE' FROM SYSTEM_RANGE(1,4096)");
        jdbc.update("INSERT INTO iam_tenant_group_member SELECT 10,31,10000+x FROM SYSTEM_RANGE(1,4096)");
        jdbc.update("UPDATE iam_tenant_member SET display_name='张%_!' WHERE id IN (102,103,201)");
        jdbc.update("DELETE FROM iam_tenant_group_member WHERE tenant_id=10 AND member_id=102");
        assertEquals(new GroupSourcePlan(true, true), memberMapper.groupSourcePlan(10, 31, 4095));
        var all = ObjectScope.all();
        var onlyChild = ObjectScope.of(List.of(new ObjectScopeClause(Set.of(), List.of(Set.of(id(12))))));
        var page = members.pageEffective(10, all, "张", 31, 2, 1, 101L);
        assertEquals(2, page.getTotal());
        assertEquals(id(102), page.getRecords().getFirst().getId());
        assertEquals(1, members.pageEffective(10, all, "%_!", 31, 1, 20).getTotal());
        assertEquals(1, members.pageEffective(10, onlyChild, "张", 31, 1, 20).getTotal());
        assertEquals(0, members.pageEffective(10, onlyChild, "%_!", 31, 1, 20).getTotal());
        var pair = memberMapper.pageTwoMultiDepartmentSearches(10, 31, 1, 1, 2, 1, "%张%");
        assertEquals(2, pair.size());
        assertEquals(id(102), pair.getFirst().getId());
        assertNull(pair.getLast().getId());
        assertTrue(pair.stream().allMatch(row -> row.getEffectiveTotal() == 2));
        jdbc.update("DELETE FROM iam_member_department WHERE tenant_id=10 AND member_id=102");
        assertEquals(0, members.pageEffective(10, all, "%_!", 31, 1, 20).getTotal());
        jdbc.update("DELETE FROM iam_tenant_group_department WHERE tenant_id=10 AND group_id=31");
        // 即使探测后切换了规则，原执行计划也只能看到实时的直接绑定。
        var after = memberMapper.pageMultiDepartmentSearch(10, 31, 0, 20, "%张%");
        assertEquals(1, after.getFirst().getEffectiveTotal());
        assertEquals(id(101), after.getFirst().getId());
    }

    @Test
    void changingPlanAtSourceThresholdPreservesDistinctMembersAndIntersectingScopes() {
        jdbc.update("INSERT INTO iam_tenant_member(id,tenant_id,account_id,display_name,status) "
                + "SELECT 10000+x,10,10000+x,'outside','ACTIVE' FROM SYSTEM_RANGE(1,4093)");
        jdbc.update("INSERT INTO iam_tenant_group_member SELECT 10,31,10000+x FROM SYSTEM_RANGE(1,4093)");
        var restricted = ObjectScope.of(List.of(
                new ObjectScopeClause(Set.of(), List.of(Set.of(id(11)), Set.of(id(12)))),
                new ObjectScopeClause(Set.of(id(102)), List.of(Set.of(id(12))))));
        assertEquals(new GroupSourcePlan(false, false), memberMapper.groupSourcePlan(10, 31, 4095));
        var small = members.pageEffective(10, restricted, "张", 31, 1, 20);
        assertEquals(1, small.getTotal());
        assertEquals(id(101), small.getRecords().getFirst().getId());

        // 101 已在组内，多一条部门来源跨过探测边界。真实人数和授权范围均不变。
        jdbc.update("INSERT INTO iam_tenant_group_department VALUES(10,31,12,FALSE)");
        assertEquals(new GroupSourcePlan(true, false), memberMapper.groupSourcePlan(10, 31, 4095));
        assertEquals(new GroupSourcePlan(false, false), memberMapper.groupSourcePlan(20, 31, 4095));
        var large = members.pageEffective(10, restricted, "张", 31, 1, 20);
        assertEquals(1, large.getTotal());
        assertEquals(List.of(id(101)), large.getRecords().stream().map(row -> row.getId()).toList());
        assertEquals(4095, members.pageEffective(10, ObjectScope.all(), null, 31, 1, 20).getTotal());
        var onlyDept = ObjectScope.of(List.of(new ObjectScopeClause(Set.of(), List.of(Set.of(id(11))))));
        var deptPage = members.pageEffective(10, onlyDept, " ", 31, 2, 1);
        assertEquals(2, deptPage.getTotal());
        assertEquals(id(102), deptPage.getRecords().getFirst().getId());
        assertTrue(members.pageEffective(10, onlyDept, null, 31, 3, 1).getRecords().isEmpty());
        assertEquals(1, members.pageEffective(10, onlyDept, "张一", 31, 1, 20).getTotal());
        var byIdAndDept = ObjectScope.of(List.of(new ObjectScopeClause(Set.of(id(101)), List.of(Set.of(id(11))))));
        assertEquals(1, members.pageEffective(10, byIdAndDept, null, 31, 1, 20).getTotal());
        var foreign = ObjectScope.of(List.of(new ObjectScopeClause(Set.of(), List.of(Set.of(id(21))))));
        assertEquals(0, members.pageEffective(10, foreign, null, 31, 1, 20).getTotal());
        jdbc.update("DELETE FROM iam_member_department WHERE tenant_id=10 AND member_id=101 AND department_id=11");
        assertEquals(1, members.pageEffective(10, onlyDept, null, 31, 1, 20).getTotal());
        assertEquals(0, members.pageEffective(10, byIdAndDept, null, 31, 1, 20).getTotal());
        var twoDepts = ObjectScope.of(List.of(new ObjectScopeClause(Set.of(), List.of(Set.of(id(11), id(12))))));
        assertEquals(2, members.pageEffective(10, twoDepts, null, 31, 1, 20).getTotal());
        assertEquals(0, members.pageEffective(10, restricted, null, 31, 1, 20).getTotal());
        assertEquals(2, members.pageEffective(10, ObjectScope.all(), "张", 31, 1, 20).getTotal());
        assertEquals(1, members.pageEffective(10, onlyDept, "张", 31, 1, 20).getTotal());
        assertEquals(0, members.pageEffective(10, foreign, "张", 31, 1, 20).getTotal());
        assertEquals(0, members.pageEffective(10, restricted, "张", 31, 1, 20).getTotal());
        jdbc.update("UPDATE iam_tenant_member SET display_name='张%_!' WHERE id=102");
        var special = members.pageEffective(10, onlyDept, " %_! ", 31, 1, 20, 101L);
        assertEquals(1, special.getTotal());
        assertEquals(id(102), special.getRecords().getFirst().getId());
        var pastLast = members.pageEffective(10, ObjectScope.all(), "%_!", 31, 2, 1, 101L);
        assertTrue(pastLast.getRecords().isEmpty());
        assertEquals(1, pastLast.getTotal());
    }

    @Test
    void springRejectsInvalidSearchBudgetAtStartup() {
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(
                    new org.springframework.core.env.SystemEnvironmentPropertySource("fixture",
                            Map.of("INGOT_IAM_GROUP_SEARCH_CONCURRENCY", "0")));
            context.registerBean(IamTenantMemberMapper.class, () -> memberMapper);
            context.register(OrganizationMemberRepository.class);
            var failure = assertThrows(org.springframework.beans.factory.BeanCreationException.class, context::refresh);
            assertInstanceOf(IllegalArgumentException.class, failure.getMostSpecificCause());
            assertTrue(failure.getMostSpecificCause().getMessage().contains("ingot.iam.group-search-concurrency"));
        }
    }

    @Test
    void sparseDepartmentSpanRechecksUnassignedMembersInsideAndOutsideItsBounds() {
        jdbc.update("INSERT INTO iam_tenant_group_department VALUES(10,32,11,FALSE)");
        jdbc.update("INSERT INTO iam_tenant_member(id,tenant_id,display_name) VALUES(1001,10,'尾行')");
        jdbc.update("INSERT INTO iam_member_department VALUES(10,1001,11,TRUE),(10,1001,12,FALSE),(10,103,12,TRUE)");
        var scope = id(12);
        // 部门 11 中有 101、102 和 1001，103 位于区间内但没有任何来源。
        var page = memberMapper.pageDepartmentEffectiveMembers(10, 32, scope, 0, 10);
        assertEquals(List.of(id(101), id(1001)), page.stream().map(row -> row.getId()).toList());
        assertEquals(3, memberMapper.pageLargeNameSearch(10, 32, 0, 1, "%").getFirst().getEffectiveTotal());
        jdbc.update("INSERT INTO iam_tenant_group_member VALUES(10,32,103)");
        assertEquals(3, memberMapper.pageDepartmentEffectiveMembers(10, 32, scope, 0, 1).getFirst().getEffectiveTotal());
        jdbc.update("DELETE FROM iam_member_department WHERE department_id=11 AND member_id=1001");
        assertEquals(2, memberMapper.pageDepartmentEffectiveMembers(10, 32, scope, 0, 1).getFirst().getEffectiveTotal());
        jdbc.update("INSERT INTO iam_member_department VALUES(10,1001,11,TRUE),(10,103,11,FALSE)");
        assertEquals(4, memberMapper.pageLargeNameSearch(10, 32, 0, 1, "%").getFirst().getEffectiveTotal());
    }

    @Test
    void emptyNameProbeUsesTheTenantAndLiteralPatternWithoutRememberingMisses() {
        var empty = memberMapper.emptyNamePage(10, "%跨租户%");
        assertNull(empty.getId());
        assertEquals(0, empty.getEffectiveTotal());
        assertNull(memberMapper.emptyNamePage(20, "%跨租户%"));
        String pattern = "%!%!_!!%";
        assertNotNull(memberMapper.emptyNamePage(10, pattern));
        jdbc.update("UPDATE iam_tenant_member SET display_name='张%_!' WHERE id=102");
        assertNull(memberMapper.emptyNamePage(10, pattern));
    }

    @Test
    void assignmentProjectionKeepsPrimaryFirstAndMatchesBothSidesByTenant() {
        jdbc.update("INSERT INTO iam_member_department VALUES(10,101,1,FALSE),(10,101,21,FALSE)");
        var views = memberQueries.departmentViews(10, List.of(id(101), id(201)));
        assertEquals(Set.of(id(101)), views.keySet());
        assertEquals(List.of("11", "1", "12"), views.get(id(101)).stream().map(view -> view.id()).toList());
        assertEquals("研发", views.get(id(101)).getFirst().name());
    }

    @Test
    void largeSearchKeepsEmptyTotalsAndRechecksTheGroupAndDepartmentAfterRename() {
        for (String pattern : List.of("%未命中%", "%跨租户%", "%停用%")) {
            var empty = memberMapper.pageLargeNameSearch(10, 31, 0, 1, pattern);
            assertEquals(1, empty.size());
            assertEquals(0, empty.getFirst().getEffectiveTotal());
            assertNull(empty.getFirst().getId());
            var pair = memberMapper.pageTwoEffectiveSearches(10, 31, 0, 1, 20, 1, pattern);
            assertEquals(List.of(1, 2), pair.stream().map(row -> row.getPageSlot()).toList());
            assertTrue(pair.stream().allMatch(row -> row.getEffectiveTotal() == 0 && row.getId() == null));
        }
        var pattern = "%新名字%";
        assertEquals(0, memberMapper.pageDepartmentNameSearch(10, 31, 0, 1, pattern, id(12)).getFirst().getEffectiveTotal());
        jdbc.update("UPDATE iam_tenant_member SET display_name='新名字' WHERE tenant_id=10");
        var match = memberMapper.pageDepartmentNameSearch(10, 31, 0, 1, pattern, id(12)).getFirst();
        assertEquals(1, match.getEffectiveTotal());
        assertEquals(id(101), match.getId());
        jdbc.update("DELETE FROM iam_member_department WHERE tenant_id=10 AND department_id=12");
        assertEquals(0, memberMapper.pageDepartmentNameSearch(10, 31, 0, 1, pattern, id(12)).getFirst().getEffectiveTotal());
    }

    @Test
    void twoSearchPagesKeepIndependentOrderRecordsAndOutOfBoundsTotals() {
        var pages = memberMapper.pageTwoEffectiveSearches(10, 31, 1, 1, 0, 2, "%张%");
        assertEquals(List.of(1, 2, 2), pages.stream().map(row -> row.getPageSlot()).toList());
        assertEquals(List.of(id(102), id(101), id(102)), pages.stream().map(row -> row.getId()).toList());
        assertTrue(pages.stream().allMatch(row -> row.getEffectiveTotal() == 2));
        assertNotSame(pages.get(0), pages.get(2));
        pages = memberMapper.pageTwoEffectiveSearches(10, 31, 5, 1, 0, 1, "%张%");
        assertEquals(2, pages.size());
        assertEquals(2, pages.getFirst().getEffectiveTotal());
        assertNull(pages.getFirst().getId());
        assertEquals(id(101), pages.getLast().getId());
    }

    @Test
    void probesOnlyTheFirstUnrestrictedPageAndRechecksLaterPages() {
        var mapper = mock(IamTenantMemberMapper.class);
        var repository = new OrganizationMemberRepository(mapper);
        when(mapper.groupSourcePlan(10, 31, 4095)).thenReturn(new GroupSourcePlan(true, false));
        when(mapper.emptyNamePage(10, "%新名字%")).thenReturn(memberMapper.emptyNamePage(10, "%新名字%"));
        assertTrue(repository.pageEffective(10, ObjectScope.all(), "新名字", 31, 1, 1).getRecords().isEmpty());
        jdbc.update("UPDATE iam_tenant_member SET display_name='新名字' WHERE tenant_id=10");
        when(mapper.pageLargeNameSearch(10, 31, 1, 1, "%新名字%"))
                .thenReturn(memberMapper.pageLargeNameSearch(10, 31, 1, 1, "%新名字%"));
        var next = repository.pageEffective(10, ObjectScope.all(), "新名字", 31, 2, 1);
        assertEquals(2, next.getTotal());
        assertEquals(id(102), next.getRecords().getFirst().getId());
        org.mockito.Mockito.verify(mapper).emptyNamePage(10, "%新名字%");
    }

    @Test
    void largeFilteredReadsShareABoundAndReleaseItAfterFailure() throws Exception {
        var mapper = mock(IamTenantMemberMapper.class);
        var repository = new OrganizationMemberRepository(mapper);
        var department = ObjectScope.of(List.of(new ObjectScopeClause(Set.of(), List.of(Set.of(id(11))))));
        when(mapper.groupSourcePlan(10, 31, 4095)).thenReturn(new GroupSourcePlan(true, false));
        when(mapper.groupSourcePlan(10, 32, 4095)).thenReturn(new GroupSourcePlan(false, false));
        var entered = new CountDownLatch(12);
        var release = new CountDownLatch(1);
        when(mapper.pageDepartmentEffectiveMembers(10, 31, id(11), 0, 20)).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(20, TimeUnit.SECONDS));
            throw new IllegalArgumentException("模拟查询异常");
        });
        var rows = memberMapper.pageAllEffectiveMembers(10, 31, 0, 20);
        when(mapper.pageAllEffectiveMembers(10, 31, 0, 20)).thenReturn(rows);
        when(mapper.pageLargeNameSearch(10, 31, 0, 20, "%张%")).thenReturn(rows);
        when(mapper.pageFilteredEffectiveMembers(eq(10L), anyLong(), eq(0L), eq(20), anyBoolean(), eq(true), any()))
                .thenReturn(rows);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var reads = new ArrayList<java.util.concurrent.Future<?>>();
            try {
                for (int i = 0; i < 12; i++) {
                    reads.add(executor.submit(() -> assertThrows(IllegalArgumentException.class,
                            () -> repository.pageEffective(10, department, null, 31, 1, 20))));
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(2, repository.pageEffective(10, ObjectScope.all(), null, 31, 1, 20).getTotal());
                assertEquals(2, repository.pageEffective(10, ObjectScope.all(), "张", 32, 1, 20).getTotal());
                assertThrows(IllegalStateException.class,
                        () -> repository.pageEffective(10, ObjectScope.all(), "张", 31, 1, 20));
            } finally {
                release.countDown();
            }
            for (var read : reads) read.get(5, TimeUnit.SECONDS);
        }
        assertEquals(2, repository.pageEffective(10, ObjectScope.all(), "张", 31, 1, 20).getTotal());
    }

    @Test
    void effectiveMembersKeepDisabledAccountAndRemovedStatus() {
        jdbc.update("INSERT INTO iam_tenant_group_department VALUES(10,42,11,FALSE)");
        jdbc.update("UPDATE iam_account SET enabled=FALSE WHERE id=2");
        jdbc.update("UPDATE iam_tenant_member SET status='REMOVED' WHERE id=101");
        var result = members.pageEffective(10, ObjectScope.all(), null, 42, 1, 20);
        assertEquals(List.of(id(101), id(102)), result.getRecords().stream().map(row -> row.getId()).toList());
    }

    private static BigInteger id(long value) { return BigInteger.valueOf(value); }
}
