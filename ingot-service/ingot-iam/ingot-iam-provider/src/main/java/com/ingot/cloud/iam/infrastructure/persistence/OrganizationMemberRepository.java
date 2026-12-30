package com.ingot.cloud.iam.infrastructure.persistence;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.function.LongFunction;
import java.util.stream.Collectors;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ingot.cloud.iam.domain.authorization.ObjectScope;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamTenantMemberMapper;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamTenantMemberEntity;
import com.ingot.cloud.iam.domain.organization.MemberStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * <p>按成员范围和浏览部门在 SQL 分页前过滤有效组织人员。</p>
 * @author jy
 * @since 1.0.0
 */
@Repository
public class OrganizationMemberRepository {
    /** 过滤查询只探测前 4096 条来源。此阈值影响连接计划，不限定成员数。 */
    private static final int GROUP_SOURCE_PROBE_LIMIT = 4096;
    private static final int DEFAULT_SEARCH_CONCURRENCY = 6;

    private final IamTenantMemberMapper members;
    /** 每个实例限制同时物化大组过滤结果的语句。先排队再借连接，给鉴权、普通分页留出余量。 */
    private final FilteredGroupReads filteredGroupReads;

    /** 手动组装时沿用单实例默认值。 */
    public OrganizationMemberRepository(IamTenantMemberMapper members) {
        this(members, DEFAULT_SEARCH_CONCURRENCY, FilteredGroupReads.MAX_FILTERED_READS);
    }

    /**
     * 按连接到同一数据库的 IAM 实例数分配大组全范围姓名搜索预算。
     * @param concurrency 本实例的搜索上限，不能超过大组过滤总上限
     * @param total 本实例同时执行大组过滤查询的总上限，包含搜索及受限范围查询
     */
    @Autowired
    public OrganizationMemberRepository(IamTenantMemberMapper members,
            @Value("${ingot.iam.group-search-concurrency:" + DEFAULT_SEARCH_CONCURRENCY + "}") int concurrency,
            @Value("${ingot.iam.group-filter-concurrency:" + FilteredGroupReads.MAX_FILTERED_READS + "}") int total) {
        this.members = members;
        this.filteredGroupReads = new FilteredGroupReads(concurrency, total);
    }

    /** 已知ID仅作少量回显，使用相同租户、成员范围和账号可用边界。 */
    public Page<IamTenantMemberEntity> page(long tenantId, ObjectScope scope, Long departmentId, String keyword,
                                          List<BigInteger> selected, int page, int size) {
        return page(tenantId, scope, departmentId, keyword, selected, page, size, null);
    }

    /** 按明确组关联分页回显，避免把完整关系ID拼回成员列表。 */
    public Page<IamTenantMemberEntity> page(long tenantId, ObjectScope scope, Long departmentId, String keyword,
                                          List<BigInteger> selected, int page, int size, Long groupId) {
        return page(tenantId, scope, departmentId, keyword, selected, page, size, groupId, null);
    }

    /** 选择器分支与现有成员范围相交，根未分配判断覆盖本租户全部实际关系。 */
    public Page<IamTenantMemberEntity> page(long tenantId, ObjectScope scope, Long departmentId, String keyword,
                                          List<BigInteger> selected, int page, int size, Long groupId, MemberPickerBranch branch) {
        var query = Wrappers.<IamTenantMemberEntity>lambdaQuery()
                .select(IamTenantMemberEntity::getId, IamTenantMemberEntity::getTenantId, IamTenantMemberEntity::getDisplayName,
                        IamTenantMemberEntity::getAvatar, IamTenantMemberEntity::getStatus)
                .eq(IamTenantMemberEntity::getTenantId, BigInteger.valueOf(tenantId))
                .inSql(IamTenantMemberEntity::getAccountId, "SELECT id FROM iam_account WHERE enabled=TRUE AND deleted_at IS NULL");
        ObjectScopeSql.restrictTenantMembers(query, scope, BigInteger.valueOf(tenantId));
        if (selected.isEmpty() && groupId == null) query.eq(IamTenantMemberEntity::getStatus, MemberStatus.ACTIVE);
        if (!selected.isEmpty()) query.in(IamTenantMemberEntity::getId, selected);
        if (groupId != null) query.apply("EXISTS(SELECT 1 FROM iam_tenant_group_member gm WHERE gm.tenant_id={0} AND gm.member_id=iam_tenant_member.id AND gm.group_id={1})", tenantId, groupId);
        if (keyword != null && !keyword.isBlank()) {
            filterDisplayName(query, keyword);
        } else if (departmentId != null) query.apply("EXISTS(SELECT 1 FROM iam_member_department md WHERE md.tenant_id={0} AND md.member_id=iam_tenant_member.id AND md.department_id={1})", tenantId, departmentId);
        if (branch != null) {
            String predicate = branch.sql("iam_tenant_member.id", "iam_tenant_member.tenant_id", "{0}");
            if (branch.departmentId() == null) query.apply(predicate);
            else query.apply(predicate, branch.departmentId());
        }
        return members.selectPage(new Page<>(page, size), query.orderByAsc(IamTenantMemberEntity::getId));
    }

    /**
     * 按组有效成员分页，展开规则与 {@link IamMembershipSql#GROUP_MEMBERSHIP} 一致，不额外排除停用账号或已移出资格。
     *
     * @param tenantId 已授权租户 ID
     * @param scope 成员读取范围
     * @param keyword 显示名包含匹配，可空
     * @param groupId 组 ID
     * @param page 页码
     * @param size 页大小
     * @return 当前页成员
     */
    public Page<IamTenantMemberEntity> pageEffective(long tenantId, ObjectScope scope, String keyword, long groupId,
            int page, int size) {
        return pageEffective(tenantId, scope, keyword, groupId, page, size, null);
    }

    /** 分别为有词和无词分页等待本实例的请求许可。回调仍须自行鉴权，并把已等待纳秒数传给分页。 */
    public <T> T withSearchAdmission(String name, LongFunction<T> request) {
        return filteredGroupReads.admit(name, request);
    }

    /** 按授权范围查组内成员。查看人仅用于隔离排队中的同条件检索，不参与授权。 */
    public Page<IamTenantMemberEntity> pageEffective(long tenantId, ObjectScope scope, String keyword, long groupId,
            int page, int size, Long viewerId) {
        return pageEffective(tenantId, scope, keyword, groupId, page, size, viewerId, 0);
    }

    /** 按已授权的组和范围分页，扣除本次检索入口已等待的纳秒数。 */
    public Page<IamTenantMemberEntity> pageEffective(long tenantId, ObjectScope scope, String keyword, long groupId,
            int page, int size, Long viewerId, long waitedNanos) {
        var result = new Page<IamTenantMemberEntity>(page, size, 0, false);
        if (scope.coversNone()) {
            return result;
        }
        String name = keyword == null || keyword.isBlank() ? null : keyword;
        var rows = scope.coversAll() && name == null
                ? members.pageAllEffectiveMembers(tenantId, groupId, result.offset(), size)
                : filteredRows(tenantId, groupId, scope, name, result.offset(), size, viewerId, waitedNanos);
        result.setTotal(rows.getFirst().getEffectiveTotal());
        if (rows.getFirst().getId() != null) {
            result.setRecords(rows);
        }
        return result;
    }

    private List<IamTenantMemberEntity> filteredRows(long tenantId, long groupId, ObjectScope scope, String name,
            long offset, int size, Long viewerId, long waitedNanos) {
        var plan = members.groupSourcePlan(tenantId, groupId, GROUP_SOURCE_PROBE_LIMIT - 1);
        boolean large = plan.large();
        BigInteger department = large ? ObjectScopeSql.singleMemberDepartment(scope) : null;
        var page = new FilteredGroupReads.Slice(offset, size);
        if (department != null && name == null) {
            return filteredGroupReads.execute(waitedNanos, null, page, ignored ->
                    members.pageDepartmentEffectiveMembers(tenantId, groupId, department, offset, size));
        }
        if (large && name != null && (scope.coversAll() || department != null)) {
            String pattern = displayNamePattern(name);
            if (department != null) {
                return filteredGroupReads.execute(waitedNanos, null, page, ignored ->
                        members.pageDepartmentNameSearch(tenantId, groupId, offset, size, pattern, department));
            }
            var search = viewerId != null
                    && !TransactionSynchronizationManager.isActualTransactionActive()
                    ? new FilteredGroupReads.Search(tenantId, viewerId, groupId, name) : null;
            boolean multiple = plan.multipleDepartments();
            return filteredGroupReads.execute(waitedNanos, search, page, second -> {
                if (second != null) {
                    return multiple
                            ? members.pageTwoMultiDepartmentSearches(tenantId, groupId, offset, size,
                                    second.offset(), second.size(), pattern)
                            : members.pageTwoEffectiveSearches(tenantId, groupId, offset, size,
                                    second.offset(), second.size(), pattern);
                }
                // 仅首屏在同一许可内判空，翻页不重复扫描。命中仍由完整查询重新核对姓名、来源与页。
                var empty = offset == 0 ? members.emptyNamePage(tenantId, pattern) : null;
                if (empty != null) return List.of(empty);
                return multiple ? members.pageMultiDepartmentSearch(tenantId, groupId, offset, size, pattern)
                        : members.pageLargeNameSearch(tenantId, groupId, offset, size, pattern);
            });
        }
        var query = effectiveFilters(tenantId, scope);
        if (name != null) filterDisplayName(query, name);
        if (!large) {
            return members.pageFilteredEffectiveMembers(tenantId, groupId, offset, size, false, name != null, query);
        }
        return filteredGroupReads.execute(waitedNanos, null, page, ignored ->
                members.pageFilteredEffectiveMembers(tenantId, groupId, offset, size, true, name != null, query));
    }

    private static void filterDisplayName(LambdaQueryWrapper<IamTenantMemberEntity> query, String keyword) {
        query.apply("display_name LIKE {0} ESCAPE '!'", displayNamePattern(keyword));
    }

    private static String displayNamePattern(String keyword) {
        return "%" + keyword.trim().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    /**
     * 使用有效成员列表的关联条件和成员范围统计可见人数。
     * @param tenantId 已授权租户 ID
     * @param scope 成员读取范围
     * @param groupId 组 ID
     * @return 可见人数
     */
    public long countEffective(long tenantId, ObjectScope scope, long groupId) {
        return members.countEffectiveMembers(tenantId, groupId, effectiveFilters(tenantId, scope));
    }

    /**
     * 按当前页组 ID 聚合与有效成员分页一致的可见人数。
     * @param tenantId 当前可信租户
     * @param scope 成员读取范围
     * @param groupIds 当前页组 ID
     * @return 组 ID 与人数，空组由调用方补零
     */
    public Map<BigInteger, Long> countEffectiveGroups(long tenantId, ObjectScope scope, List<BigInteger> groupIds) {
        if (groupIds.isEmpty() || scope.coversNone()) {
            return Map.of();
        }
        BigInteger tenant = BigInteger.valueOf(tenantId);
        var query = Wrappers.<IamTenantMemberEntity>lambdaQuery();
        ObjectScopeSql.restrictTenantMembers(query, scope, tenant);
        return members.countEffectiveGroups(tenant, groupIds, query).stream()
                .collect(Collectors.toMap(IamTenantMemberMapper.EffectiveGroupCount::groupId,
                        IamTenantMemberMapper.EffectiveGroupCount::memberCount));
    }

    private LambdaQueryWrapper<IamTenantMemberEntity> effectiveFilters(long tenantId, ObjectScope scope) {
        var query = Wrappers.<IamTenantMemberEntity>lambdaQuery()
                .eq(IamTenantMemberEntity::getTenantId, BigInteger.valueOf(tenantId));
        ObjectScopeSql.restrictTenantMembers(query, scope, BigInteger.valueOf(tenantId));
        return query;
    }

    /** 批量判断真实零任职，不使用过滤后的可见部门投影推断。 */
    public java.util.Set<BigInteger> unassigned(long tenantId, List<BigInteger> ids) {
        return unassigned(tenantId, ids, ObjectScope.all());
    }

    /** 零关系显示投影仍与成员完整SQL范围求交，保留ID与部门集合的交集。 */
    public java.util.Set<BigInteger> unassigned(long tenantId, List<BigInteger> ids, ObjectScope scope) {
        if (ids.isEmpty()) return java.util.Set.of();
        var query = Wrappers.<IamTenantMemberEntity>lambdaQuery()
                .select(IamTenantMemberEntity::getId).eq(IamTenantMemberEntity::getTenantId, BigInteger.valueOf(tenantId))
                .in(IamTenantMemberEntity::getId, ids)
                .apply("NOT EXISTS(SELECT 1 FROM iam_member_department md WHERE md.tenant_id=iam_tenant_member.tenant_id AND md.member_id=iam_tenant_member.id)");
        ObjectScopeSql.restrictTenantMembers(query, scope, BigInteger.valueOf(tenantId));
        return members.selectList(query).stream().map(IamTenantMemberEntity::getId).collect(java.util.stream.Collectors.toSet());
    }
}
