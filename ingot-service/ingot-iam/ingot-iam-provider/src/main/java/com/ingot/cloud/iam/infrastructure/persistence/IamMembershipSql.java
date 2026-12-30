package com.ingot.cloud.iam.infrastructure.persistence;

/**
 * <p>集中定义按部门任职展开成员归属的递归 SQL 片段，保证授权求值、开通判定、人数统计与委派接收人使用同一套规则。</p>
 *
     * <p>组、人群和委派接收人都可以按部门授予，部门规则可声明是否连带下级。成员归属不做物化，
     * 每次求值都从任职关系与部门树推导，任职变化立即生效。片段是编译期常量，
     * 供 {@code @Select} 拼接或 Wrapper EXISTS；使用时必须绑定可信 {@code tenantId} 与组/成员 ID。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class IamMembershipSql {
    /**
     * 成员视角的部门公共表 {@code member_reach}：本人任职部门及其全部上级。
     *
     * <p>{@code direct} 标记该部门是否为成员本人的任职部门，部门规则命中条件为
     * {@code direct OR include_descendants}：本人任职部门总是命中，上级部门只在规则连带下级时命中。
     * 必须作为整段 SQL 的开头，后续可追加 {@link #MEMBER_GROUPS}。</p>
     */
    public static final String DEPARTMENT_REACH = """
            WITH RECURSIVE member_reach (id, direct) AS (
                SELECT md.department_id,TRUE FROM iam_member_department md
                 WHERE md.tenant_id=#{tenantId} AND md.member_id=#{memberId}
                UNION
                SELECT d.parent_id,FALSE FROM member_reach r
                  JOIN iam_department d ON d.tenant_id=#{tenantId} AND d.id=r.id
                 WHERE d.parent_id IS NOT NULL
            )
            """;
    /**
     * 成员所属租户组的公共表 {@code member_groups}：显式成员并入按部门授予的组。
     *
     * <p>以逗号开头，只能紧跟 {@link #DEPARTMENT_REACH} 使用。</p>
     */
    public static final String MEMBER_GROUPS = """
            , member_groups (id) AS (
                SELECT gm.group_id FROM iam_tenant_group_member gm
                 WHERE gm.tenant_id=#{tenantId} AND gm.member_id=#{memberId}
                UNION
                SELECT gd.group_id FROM iam_tenant_group_department gd
                  JOIN member_reach r ON r.id=gd.department_id
                 WHERE gd.tenant_id=#{tenantId} AND (r.direct OR gd.include_descendants)
            )
            """;
    /**
     * 成员所属租户组的判定条件，配合 {@link #MEMBER_GROUPS} 使用。
     *
     * <p>以空格开头：文本块会去掉行尾空白，拼接处不能依赖前一段的尾随空格。</p>
     */
    public static final String IN_MEMBER_GROUPS = " IN (SELECT id FROM member_groups)";
    /**
     * 委派接收人判定条件：接收成员名单直接命中，或接收部门按 {@link #DEPARTMENT_REACH} 命中任职关系。
     *
     * <p>以 {@code AND} 开头，供求值 SQL 在已定位委派行别名 {@code d} 后追加；
     * 只适用于租户域，平台委派没有部门维度。</p>
     */
    public static final String AND_TENANT_RECIPIENT_REACHED = """
             AND (EXISTS (
                    SELECT 1 FROM iam_delegation_recipient_member rm
                     WHERE rm.delegation_id=d.id AND rm.tenant_id=#{tenantId}
                       AND rm.tenant_member_id=#{memberId})
                  OR EXISTS (
                    SELECT 1 FROM iam_delegation_recipient_department rd
                      JOIN member_reach r ON r.id=rd.department_id
                     WHERE rd.delegation_id=d.id AND rd.tenant_id=#{tenantId}
                       AND (r.direct OR rd.include_descendants)))
            """;
    /**
     * 平台委派接收人判定条件：只按接收成员名单命中。
     *
     * <p>以 {@code AND} 开头，供求值 SQL 在已定位委派行别名 {@code d} 后追加。</p>
     */
    public static final String AND_PLATFORM_RECIPIENT_REACHED = """
             AND d.platform_administrator_id<>#{memberId}
             AND EXISTS (
                    SELECT 1 FROM iam_delegation_recipient_member rm
                     WHERE rm.delegation_id=d.id AND rm.platform_member_id=#{memberId})
            """;
    /**
     * 平台派生组的全部成员持续符合接收名单且组非空，任何扩大立即失败关闭。
     */
    public static final String AND_PLATFORM_GROUP_RECIPIENTS_REACHED = """
             AND NOT EXISTS(SELECT 1 FROM iam_platform_group_member self_member
                WHERE self_member.group_id=ra.platform_group_id AND self_member.member_id=d.platform_administrator_id)
             AND EXISTS(SELECT 1 FROM iam_platform_group_member gm WHERE gm.group_id=ra.platform_group_id)
             AND NOT EXISTS(SELECT 1 FROM iam_platform_group_member gm
               WHERE gm.group_id=ra.platform_group_id AND NOT EXISTS(
                 SELECT 1 FROM iam_delegation_recipient_member rm
                  WHERE rm.delegation_id=d.id AND rm.platform_member_id=gm.member_id))
            """;

    /**
     * 派生授权的角色版本仍在委派白名单内的判定条件。
     *
     * <p>以 {@code AND} 开头，供求值 SQL 在已定位委派行别名 {@code d} 与分配行别名 {@code ra} 后追加。</p>
     */
    public static final String AND_REVISION_STILL_ALLOWED = """
             AND EXISTS (
                    SELECT 1 FROM iam_delegation_role_revision dr
                     WHERE dr.delegation_id=d.id AND dr.revision_id=ra.revision_id)
            """;

    /**
     * 平台派生分配持续核对期限模式，长期授权仍受来源失效边界约束。
     */
    public static final String AND_PLATFORM_DURATION_ALLOWED = """
             AND (d.valid_from IS NULL OR ra.valid_from>=d.valid_from)
             AND (d.valid_until IS NULL OR ra.valid_until<=d.valid_until
                  OR (ra.valid_until IS NULL AND d.assignment_duration_mode='UNLIMITED'))
             AND (d.assignment_duration_mode='UNLIMITED' OR (ra.valid_until IS NOT NULL
                  AND TIMESTAMPDIFF(MICROSECOND,ra.valid_from,ra.valid_until)
                      <=d.max_assignment_duration_seconds*1000000+FLOOR(d.max_assignment_duration_nanos/1000)))
            """;

    /** 直接绑定和部门来源共享同一组、租户参数。递归部门始终去重。 */
    private static final String GROUP_REACH = """
            WITH RECURSIVE group_reach (id, deep) AS (
                SELECT gd.department_id,gd.include_descendants FROM iam_tenant_group_department gd
                 WHERE gd.tenant_id=#{tenantId} AND gd.group_id=#{groupId}
                UNION
                SELECT d.id,TRUE FROM group_reach g
                  JOIN iam_department d ON d.tenant_id=#{tenantId} AND d.parent_id=g.id
                 WHERE g.deep
            )
            """;
    private static final String GROUP_DIRECT = """
            SELECT gm.member_id FROM iam_tenant_group_member gm
             WHERE gm.tenant_id=#{tenantId} AND gm.group_id=#{groupId}
            """;

    private static final String GROUP_FROM_DEPARTMENTS = """
            SELECT /*+ JOIN_FIXED_ORDER() */ md.member_id FROM group_reach g
              JOIN iam_member_department md ON md.tenant_id=#{tenantId} AND md.department_id=g.id
            """;

    /** 组视角的有效成员集合，显式成员并入部门来源后去重。 */
    public static final String GROUP_MEMBERSHIP = GROUP_REACH + GROUP_DIRECT + " UNION " + GROUP_FROM_DEPARTMENTS;

    private static final String REACHED_SOURCES = GROUP_DIRECT + " UNION ALL " + GROUP_FROM_DEPARTMENTS;

    /** 来源允许重复。只用于有界探测或半连接，不能直接计数或分页。 */
    public static final String GROUP_SOURCES = GROUP_REACH + REACHED_SOURCES;

    private static final String GROUP_CANDIDATES = GROUP_REACH + ", candidates (member_id) AS ( ";

    /** 单部门任职由复合主键保证租户、部门内每人唯一。 */
    public static final String LARGE_DEPARTMENT = GROUP_CANDIDATES + """
            SELECT member_id FROM iam_member_department
             WHERE tenant_id=#{tenantId} AND department_id=#{departmentId}
            """;

    private static final String TENANT_NAME_MATCHES = """
            SELECT /*+ INDEX(iam_tenant_member idx_iam_tenant_member_name) */ id AS member_id
              FROM iam_tenant_member WHERE tenant_id=#{tenantId} AND display_name LIKE #{pattern} ESCAPE '!'
            """;

    /** 大组姓名检索先按租户取唯一候选。调用方在此处追加已授权的单部门条件。 */
    public static final String LARGE_NAME_SEARCH = GROUP_CANDIDATES + TENANT_NAME_MATCHES;

    private static final String SOURCE_MEMBERS = "(SELECT /*+ SEMIJOIN(FIRSTMATCH) */ "
            + "src.member_id + 0 FROM (" + REACHED_SOURCES + ") src)";

    /** 多条部门规则下的全范围姓名检索。按唯一成员做半连接，重复来源不会放大结果。 */
    public static final String MULTI_DEPARTMENT_SEARCH = GROUP_REACH + ", membership (member_id) AS ( "
            + TENANT_NAME_MATCHES + " AND id IN " + SOURCE_MEMBERS + ") ";

    private static final int COVERAGE_SAMPLE = 16;
    private static final int GAP_LIMIT = 129;

    /**
     * 用样本选取一个组内可达部门，不要求样本全部在该部门。样本只影响执行路径。
     * 复合外键保证任职的成员属于同租户，主键保证每人只计一次。人数填满首尾 ID 间所有整数时，
     * 该区间必有来源。ID 稀疏时，只有人数等于区间内全部租户成员数才能证明同样的结论。
     * 没有证明覆盖的候选逐一核对全部来源，达到上限时丢弃截断结果并回到完整半连接。
     * 证明、过滤、计数和取页在同一语句内完成，覆盖区间不扩大原授权候选集合。
     */
    public static final String FILTERED_MEMBERSHIP = """
            ), covering_department (id) AS (
                SELECT /*+ JOIN_FIXED_ORDER() */ md.department_id AS id
                  FROM (SELECT /*+ NO_MERGE(seed) */ seed.member_id FROM candidates seed LIMIT\s""" + COVERAGE_SAMPLE + " " + """
                       ) pick
                  JOIN iam_member_department md ON md.tenant_id=#{tenantId} AND md.member_id=pick.member_id
                  JOIN group_reach g ON g.id=md.department_id
                 GROUP BY md.department_id
                 ORDER BY COUNT(*) DESC, md.department_id LIMIT 1
            ), department_span (first_id, last_id, members) AS (
                SELECT (SELECT /*+ INDEX(lo idx_iam_department_members) */ lo.member_id FROM iam_member_department lo
                         WHERE lo.tenant_id=#{tenantId} AND lo.department_id=c.id ORDER BY lo.member_id LIMIT 1),
                       (SELECT /*+ INDEX(hi idx_iam_department_members) */ hi.member_id FROM iam_member_department hi
                         WHERE hi.tenant_id=#{tenantId} AND hi.department_id=c.id ORDER BY hi.member_id DESC LIMIT 1),
                       (SELECT /*+ INDEX(md idx_iam_department_members) */ COUNT(*) FROM iam_member_department md
                         WHERE md.tenant_id=#{tenantId} AND md.department_id=c.id)
                  FROM covering_department c LIMIT 1
            ), covered (first_id, last_id) AS (
                SELECT CASE WHEN s.last_id-s.first_id=s.members-1 THEN s.first_id
                            WHEN s.members=(SELECT /*+ INDEX(m uk_iam_tenant_member_domain) */ COUNT(*)
                                   FROM iam_tenant_member m WHERE m.tenant_id=#{tenantId}
                                    AND m.id BETWEEN s.first_id AND s.last_id) THEN s.first_id
                       END AS first_id, s.last_id
                  FROM department_span s LIMIT 1
            ), gaps (member_id) AS (
                SELECT /*+ NO_MERGE(h) */ h.member_id FROM candidates h
                  LEFT JOIN covered c ON TRUE
                 WHERE c.first_id IS NULL OR h.member_id NOT BETWEEN c.first_id AND c.last_id
                 LIMIT\s""" + GAP_LIMIT + " " + """
            ), excluded (member_id) AS (
                SELECT h.member_id FROM gaps h
                 WHERE\s""" + GAP_LIMIT + " " + """
                       > (SELECT COUNT(*) FROM gaps)
                   AND NOT EXISTS (SELECT /*+ NO_SEMIJOIN() */ 1 FROM iam_tenant_group_member gm
                        WHERE gm.tenant_id=#{tenantId} AND gm.group_id=#{groupId} AND gm.member_id=h.member_id)
                   AND NOT EXISTS (SELECT /*+ NO_SEMIJOIN() JOIN_FIXED_ORDER() */ 1 FROM iam_member_department md
                         JOIN group_reach g ON g.id=md.department_id
                        WHERE md.tenant_id=#{tenantId} AND md.member_id=h.member_id)
            ), membership (member_id) AS (
                SELECT /*+ NO_MERGE(hit) */ hit.member_id FROM candidates hit
                 WHERE\s""" + GAP_LIMIT + " " + """
                       > (SELECT COUNT(*) FROM gaps)
                   AND hit.member_id NOT IN (SELECT /*+ SEMIJOIN(FIRSTMATCH) NO_MERGE(e) */
                       e.member_id + 0 FROM excluded e)
                UNION ALL
                SELECT /*+ NO_MERGE(t) */ t.member_id FROM candidates t
                 WHERE (SELECT COUNT(*) FROM gaps) >=""" + GAP_LIMIT + " " + """
                   AND t.member_id IN\s""" + SOURCE_MEMBERS + ") ";

    // 大组半连接每个连接缓冲 4 MiB、每次排序 3 MiB。分页的多份 ID 中间表只需定长列，
    // 用语句级 MEMORY 减少并发分配峰值，不改连接默认值和临时表大小上限。
    private static final String GROUP_BUFFERS = "/*+ SET_VAR(internal_tmp_mem_storage_engine=MEMORY) "
            + "SET_VAR(join_buffer_size=4194304) SET_VAR(sort_buffer_size=3145728) */ ";

    private static final String PAGE_COLUMNS = """
            totals.effectiveTotal, m.id, m.tenant_id AS tenantId, m.display_name AS displayName,
                   m.avatar, m.phone, m.email, m.status
            """;
    private static final String COUNT_AND_PAGE = """
              FROM (SELECT /*+ NO_MERGE(membership) */ COUNT(*) AS effectiveTotal FROM membership) totals
              LEFT JOIN (SELECT /*+ NO_MERGE(membership) */ member_id FROM membership
            """;
    private static final String MEMBER_DETAIL = """
              LEFT JOIN iam_tenant_member m ON m.tenant_id=#{tenantId} AND m.id=p.member_id
            """;
    private static final String FIRST_PAGE = PAGE_COLUMNS + COUNT_AND_PAGE + """
                          ORDER BY member_id LIMIT #{size} OFFSET #{offset}) p ON TRUE
            """ + MEMBER_DETAIL;

    /** 计数和取页复用已去重集合。越界时仍返回总数，仅对当页成员取资料。 */
    public static final String EFFECTIVE_PAGE = "SELECT " + FIRST_PAGE + " ORDER BY p.member_id";

    /** 大组半连接的计数和分页使用同一份唯一成员集合。 */
    public static final String LARGE_FILTERED_PAGE = "SELECT " + GROUP_BUFFERS + FIRST_PAGE + " ORDER BY p.member_id";

    /** 两个已排队请求只共用 SQL 内的筛选集合。每页独立排序、取资料，越界时也带自己的总数行。 */
    public static final String TWO_EFFECTIVE_PAGES = "SELECT " + GROUP_BUFFERS + "1 AS pageSlot, " + FIRST_PAGE
            + " UNION ALL SELECT 2 AS pageSlot, " + PAGE_COLUMNS + COUNT_AND_PAGE + """
                          ORDER BY member_id LIMIT #{secondSize} OFFSET #{secondOffset}) p ON TRUE
            """ + MEMBER_DETAIL + " ORDER BY pageSlot, id";

    private IamMembershipSql() { }
}
