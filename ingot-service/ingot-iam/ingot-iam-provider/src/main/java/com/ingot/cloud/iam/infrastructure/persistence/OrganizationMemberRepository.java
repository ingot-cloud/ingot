package com.ingot.cloud.iam.infrastructure.persistence;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ingot.cloud.iam.domain.authorization.ObjectScope;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamTenantMemberMapper;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamTenantMemberEntity;
import com.ingot.cloud.iam.domain.organization.MemberStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

/**
 * <p>按成员范围和浏览部门在 SQL 分页前过滤有效组织人员。</p>
 * @author jy
 * @since 1.0.0
 */
@Repository
@RequiredArgsConstructor
public class OrganizationMemberRepository {
    private final IamTenantMemberMapper members;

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
            String search = "%" + keyword.trim().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            query.apply("display_name LIKE {0} ESCAPE '!'", search);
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
        var query = effectiveQuery(tenantId, scope, groupId)
                .select(IamTenantMemberEntity::getId, IamTenantMemberEntity::getTenantId, IamTenantMemberEntity::getDisplayName,
                        IamTenantMemberEntity::getAvatar, IamTenantMemberEntity::getPhone,
                        IamTenantMemberEntity::getEmail, IamTenantMemberEntity::getStatus);
        if (keyword != null && !keyword.isBlank()) {
            String search = "%" + keyword.trim().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            query.apply("display_name LIKE {0} ESCAPE '!'", search);
        }
        return members.selectPage(new Page<>(page, size), query.orderByAsc(IamTenantMemberEntity::getId));
    }

    /**
     * 使用有效成员列表的关联条件和成员范围统计可见人数。
     * @param tenantId 已授权租户 ID
     * @param scope 成员读取范围
     * @param groupId 组 ID
     * @return 可见人数
     */
    public long countEffective(long tenantId, ObjectScope scope, long groupId) {
        return members.selectCount(effectiveQuery(tenantId, scope, groupId));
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

    private LambdaQueryWrapper<IamTenantMemberEntity> effectiveQuery(long tenantId, ObjectScope scope, long groupId) {
        var query = Wrappers.<IamTenantMemberEntity>lambdaQuery()
                .eq(IamTenantMemberEntity::getTenantId, BigInteger.valueOf(tenantId));
        ObjectScopeSql.restrictTenantMembers(query, scope, BigInteger.valueOf(tenantId));
        return query.apply(IamMembershipSql.MEMBERSHIP_EXISTS, tenantId, groupId);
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
