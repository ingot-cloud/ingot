package com.ingot.cloud.iam.infrastructure.persistence.mapper;

import java.math.BigInteger;
import java.util.List;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.toolkit.Constants;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.ingot.cloud.iam.infrastructure.persistence.IamPersistence;
import com.ingot.cloud.iam.infrastructure.persistence.IamMembershipSql;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamTenantMemberEntity;
import com.ingot.framework.data.mybatis.common.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * <p>映射iam_tenant_member，由 IAM Repository 显式限定归属，不应用旧租户及权限语义。</p>
 * @author jy
 * @since 1.0.0
 * @apiNote 仅持久化 Repository 使用，租户操作必须在 Wrapper 或具名 SQL 中绑定可信 tenantId。
 */
@Mapper
@InterceptorIgnore(tenantLine = IamPersistence.EXPLICIT_BOUNDARY, dataPermission = IamPersistence.EXPLICIT_BOUNDARY)
public interface IamTenantMemberMapper extends BaseMapper<IamTenantMemberEntity> {
    /** 已按成员范围与字段裁剪的候选集，只投影当前头像引用。 */
    @Select("""
            <script>
            SELECT id,tenant_id AS tenantId,avatar FROM iam_tenant_member
             WHERE tenant_id=#{tenantId} AND id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    java.util.List<IamTenantMemberEntity> avatarReferences(
            @Param("tenantId") BigInteger tenantId, @Param("ids") java.util.Collection<BigInteger> ids);

    /**
     * 锁定当前租户成员，调用方须处于事务中并提供可信 tenantId。
     * @param tenantId 已授权租户 ID
     * @param id 租户成员 ID
     * @return 成员记录，不存在时为空
     */
    @Select("SELECT m.id,m.tenant_id AS tenantId,m.status,m.version FROM iam_tenant_member m JOIN iam_account a ON a.id=m.account_id WHERE m.tenant_id=#{tenantId} AND m.id=#{id} AND a.enabled=TRUE AND a.deleted_at IS NULL FOR UPDATE")
    IamTenantMemberEntity lock(@Param("tenantId") BigInteger tenantId, @Param("id") BigInteger id);

    /**
     * 锁定当前租户成员，包含已移出，不要求账号当前启用。
     *
     * @param tenantId 已授权租户 ID
     * @param id 租户成员 ID
     * @return 成员记录，不存在时为空
     */
    @Select("""
            SELECT m.id,m.tenant_id AS tenantId,m.account_id AS accountId,m.display_name AS displayName,
                   m.avatar,m.phone,m.email,m.status,m.version
              FROM iam_tenant_member m
             WHERE m.tenant_id=#{tenantId} AND m.id=#{id}
             FOR UPDATE
            """)
    IamTenantMemberEntity lockAny(@Param("tenantId") BigInteger tenantId, @Param("id") BigInteger id);

    /**
     * 按账号锁定当前租户成员资格，包含已移出。
     *
     * @param tenantId 已授权租户 ID
     * @param accountId 全局账号 ID
     * @return 成员记录，不存在时为空
     */
    @Select("""
            SELECT m.id,m.tenant_id AS tenantId,m.account_id AS accountId,m.display_name AS displayName,
                   m.avatar,m.phone,m.email,m.status,m.version
              FROM iam_tenant_member m
             WHERE m.tenant_id=#{tenantId} AND m.account_id=#{accountId}
             FOR UPDATE
            """)
    IamTenantMemberEntity lockByAccount(@Param("tenantId") BigInteger tenantId, @Param("accountId") BigInteger accountId);
    /** 验证本组织真实拥有者与账号当前有效；不使用客户端标志。 */
    @org.apache.ibatis.annotations.Select("""
        SELECT COUNT(*) FROM iam_tenant t JOIN iam_tenant_member m ON m.tenant_id=t.id AND m.id=t.owner_member_id
          JOIN iam_account a ON a.id=m.account_id
         WHERE t.id=#{tenantId} AND m.id=#{memberId} AND t.enabled=TRUE AND t.deleted_at IS NULL
           AND m.status='ACTIVE' AND a.enabled=TRUE AND a.deleted_at IS NULL
        """)
    long currentOwner(@org.apache.ibatis.annotations.Param("tenantId") BigInteger tenantId,
                      @org.apache.ibatis.annotations.Param("memberId") BigInteger memberId);


    /**
     * 先展开并去重指定组的有效成员，再按主键匹配租户、可见范围和名称。
     * MySQL 的连接顺序提示避免人数统计退化为逐租户成员探测组关系。
     */
    @Select("SELECT /*+ JOIN_FIXED_ORDER() */ COUNT(*) FROM (" + IamMembershipSql.GROUP_MEMBERSHIP
            + ") membership JOIN iam_tenant_member ON iam_tenant_member.id=membership.member_id "
            + "AND iam_tenant_member.tenant_id=#{tenantId} ${ew.customSqlSegment}")
    long countEffectiveMembers(@Param("tenantId") long tenantId, @Param("groupId") long groupId,
            @Param(Constants.WRAPPER) Wrapper<IamTenantMemberEntity> filters);

    /** 两类关系均以 (tenant_id, member_id) 外键指向成员，全范围无搜索时不必逐人回查。 */
    @Select("WITH membership AS (" + IamMembershipSql.GROUP_MEMBERSHIP + ") " + IamMembershipSql.EFFECTIVE_PAGE)
    List<IamTenantMemberEntity> pageAllEffectiveMembers(@Param("tenantId") long tenantId,
            @Param("groupId") long groupId, @Param("offset") long offset, @Param("size") int size);

    /** 探测只决定执行计划。分页语句在自己的快照内独立核对成员来源。 */
    record GroupSourcePlan(boolean large, boolean multipleDepartments) { }

    /** 只探测来源行阈值和第二条显式部门规则，不统计整组人数。 */
    @Select("""
            SELECT COUNT(*) AS large,
                   EXISTS (SELECT 1 FROM iam_tenant_group_department
                                 WHERE tenant_id=#{tenantId} AND group_id=#{groupId} LIMIT 1 OFFSET 1) AS multipleDepartments
              FROM (""" + IamMembershipSql.GROUP_SOURCES + " LIMIT 1 OFFSET #{offset}) sample_rows")
    GroupSourcePlan groupSourcePlan(@Param("tenantId") long tenantId, @Param("groupId") long groupId,
            @Param("offset") int offset);

    /** 姓名包含匹配可用覆盖索引，保留主键计划。 */
    String SEARCH_INDEX = "/*+ INDEX(iam_tenant_member PRIMARY, idx_iam_tenant_member_name) */";

    /** 组关系已经 UNION 去重，成员主键匹配和范围 EXISTS 不会产生重复行。 */
    String FILTERED_MEMBERSHIP = " rel.member_id FROM (" + IamMembershipSql.GROUP_MEMBERSHIP
            + ") rel JOIN iam_tenant_member ON iam_tenant_member.id=rel.member_id "
            + "AND iam_tenant_member.tenant_id=#{tenantId} ${ew.customSqlSegment}) ";

    /** 小组优先按组关系匹配，大组允许部门半连接或姓名覆盖索引。 */
    @Select("<script>WITH membership AS (SELECT "
            + "<choose><when test='!large'>/*+ JOIN_FIXED_ORDER() */</when>"
            + "<when test='search'>" + SEARCH_INDEX + "</when></choose>"
            + FILTERED_MEMBERSHIP + IamMembershipSql.EFFECTIVE_PAGE + "</script>")
    List<IamTenantMemberEntity> pageFilteredEffectiveMembers(@Param("tenantId") long tenantId,
            @Param("groupId") long groupId, @Param("offset") long offset, @Param("size") int size,
            @Param("large") boolean large, @Param("search") boolean search,
            @Param(Constants.WRAPPER) Wrapper<IamTenantMemberEntity> filters);

    /** 全范围大组检索的空页证明。仅在租户内没有任何同名候选时返回总数行。 */
    @Select("""
            SELECT 0 AS effectiveTotal WHERE NOT EXISTS (
                SELECT /*+ INDEX(m idx_iam_tenant_member_name) */ 1 FROM iam_tenant_member m
                 WHERE m.tenant_id=#{tenantId} AND m.display_name LIKE #{pattern} ESCAPE '!')
            """)
    IamTenantMemberEntity emptyNamePage(@Param("tenantId") long tenantId, @Param("pattern") String pattern);

    /** 大组全范围姓名检索。两种固定范围分别绑定，避免逐次解析整条分页语句。 */
    @Select(IamMembershipSql.LARGE_NAME_SEARCH + IamMembershipSql.FILTERED_MEMBERSHIP + IamMembershipSql.LARGE_FILTERED_PAGE)
    List<IamTenantMemberEntity> pageLargeNameSearch(@Param("tenantId") long tenantId, @Param("groupId") long groupId,
            @Param("offset") long offset, @Param("size") int size, @Param("pattern") String pattern);

    /** 全范围检索直接核对组内全部来源，不再先物化一份姓名候选。 */
    @Select(IamMembershipSql.MULTI_DEPARTMENT_SEARCH + IamMembershipSql.LARGE_FILTERED_PAGE)
    List<IamTenantMemberEntity> pageMultiDepartmentSearch(@Param("tenantId") long tenantId,
            @Param("groupId") long groupId, @Param("offset") long offset, @Param("size") int size,
            @Param("pattern") String pattern);

    /** 仅用于同一查看人已获准配对的两次全范围查询。 */
    @Select(IamMembershipSql.MULTI_DEPARTMENT_SEARCH + IamMembershipSql.TWO_EFFECTIVE_PAGES)
    List<IamTenantMemberEntity> pageTwoMultiDepartmentSearches(@Param("tenantId") long tenantId,
            @Param("groupId") long groupId, @Param("offset") long offset, @Param("size") int size,
            @Param("secondOffset") long secondOffset, @Param("secondSize") int secondSize,
            @Param("pattern") String pattern);

    /** 恰好一个部门时，先求任职交集再分页计数。 */
    @Select(IamMembershipSql.LARGE_NAME_SEARCH
            + " AND id IN (SELECT /*+ SEMIJOIN(FIRSTMATCH) NO_MERGE(apt) */ "
            + "apt.member_id + 0 FROM (SELECT member_id FROM iam_member_department "
            + "WHERE tenant_id=#{tenantId} AND department_id=#{departmentId}) apt) "
            + IamMembershipSql.FILTERED_MEMBERSHIP + IamMembershipSql.LARGE_FILTERED_PAGE)
    List<IamTenantMemberEntity> pageDepartmentNameSearch(@Param("tenantId") long tenantId, @Param("groupId") long groupId,
            @Param("offset") long offset, @Param("size") int size, @Param("pattern") String pattern,
            @Param("departmentId") BigInteger departmentId);

    /** 同一查看人、租户、组和姓名包含条件下的两个全范围分页，返回行按槽位及成员 ID 排序。 */
    @Select(IamMembershipSql.LARGE_NAME_SEARCH + IamMembershipSql.FILTERED_MEMBERSHIP + IamMembershipSql.TWO_EFFECTIVE_PAGES)
    List<IamTenantMemberEntity> pageTwoEffectiveSearches(@Param("tenantId") long tenantId,
            @Param("groupId") long groupId, @Param("offset") long offset, @Param("size") int size,
            @Param("secondOffset") long secondOffset, @Param("secondSize") int secondSize,
            @Param("pattern") String pattern);

    /** 仅限一个部门且无其他条件。任职主键保证该租户、部门下每个成员只命中一次。 */
    @Select(IamMembershipSql.LARGE_DEPARTMENT + IamMembershipSql.FILTERED_MEMBERSHIP + IamMembershipSql.LARGE_FILTERED_PAGE)
    List<IamTenantMemberEntity> pageDepartmentEffectiveMembers(@Param("tenantId") long tenantId,
            @Param("groupId") long groupId, @Param("departmentId") BigInteger departmentId,
            @Param("offset") long offset, @Param("size") int size);

    /**
     * 一次统计当前页各组的有效成员，在关联内去重后应用同一成员读取范围。
     * @param tenantId 当前可信租户
     * @param groupIds 已分页的组 ID
     * @param scope 已编译的成员读取范围
     * @return 有可见成员的组及人数
     */
    @Select("""
            <script>
            WITH RECURSIVE reach (group_id, department_id, deep) AS (
                SELECT group_id, department_id, include_descendants
                  FROM iam_tenant_group_department
                 WHERE tenant_id=#{tenantId} AND group_id IN
                   <foreach collection="pageGroupIds" item="id" open="(" separator="," close=")">#{id}</foreach>
                UNION
                SELECT r.group_id, d.id, TRUE FROM reach r
                  JOIN iam_department d ON d.tenant_id=#{tenantId} AND d.parent_id=r.department_id
                 WHERE r.deep
            ), membership (group_id, member_id) AS (
                SELECT group_id, member_id FROM iam_tenant_group_member
                 WHERE tenant_id=#{tenantId} AND group_id IN
                   <foreach collection="pageGroupIds" item="id" open="(" separator="," close=")">#{id}</foreach>
                UNION
                SELECT r.group_id, md.member_id FROM reach r
                  JOIN iam_member_department md ON md.tenant_id=#{tenantId} AND md.department_id=r.department_id
            )
            SELECT membership.group_id AS groupId, COUNT(*) AS memberCount
              FROM membership
              JOIN iam_tenant_member ON iam_tenant_member.tenant_id=#{tenantId}
                                    AND iam_tenant_member.id=membership.member_id
            ${ew.customSqlSegment}
             GROUP BY membership.group_id
            </script>
            """)
    List<EffectiveGroupCount> countEffectiveGroups(@Param("tenantId") BigInteger tenantId,
            @Param("pageGroupIds") List<BigInteger> groupIds, @Param(Constants.WRAPPER) Wrapper<IamTenantMemberEntity> scope);

    /**
     * 可见组成员聚合行。
     * @author jy
     * @since 1.0.0
     */
    record EffectiveGroupCount(BigInteger groupId, long memberCount) { }
}
