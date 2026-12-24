package com.ingot.cloud.iam.infrastructure.persistence.mapper;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.List;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.ingot.cloud.iam.infrastructure.persistence.IamPersistence;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamAuthorizationAuditEntity;
import com.ingot.framework.data.mybatis.common.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * <p>映射iam_authorization_audit，由 IAM Repository 显式限定归属，不应用旧租户及权限语义。</p>
 * @author jy
 * @since 1.0.0
 * @apiNote 仅持久化 Repository 使用，租户操作必须在 Wrapper 或具名 SQL 中绑定可信 tenantId。
 */
@Mapper
@InterceptorIgnore(tenantLine = IamPersistence.EXPLICIT_BOUNDARY, dataPermission = IamPersistence.EXPLICIT_BOUNDARY)
public interface IamAuthorizationAuditMapper extends BaseMapper<IamAuthorizationAuditEntity> {
    /** 平台分配写事务内固化来源，后续操作只能补齐创建人或标记本人操作。 */
    @Insert("""
            INSERT INTO iam_assignment_provenance (assignment_id,creator_member_id,self_assigned)
            SELECT a.id, #{creator}, CASE WHEN a.platform_member_id=#{actor} THEN TRUE ELSE FALSE END
              FROM iam_role_assignment a WHERE a.id=#{assignment} AND a.domain='PLATFORM' AND a.tenant_id IS NULL
            ON DUPLICATE KEY UPDATE creator_member_id=COALESCE(creator_member_id,VALUES(creator_member_id)),
                                    self_assigned=self_assigned OR VALUES(self_assigned)
            """)
    void recordAssignmentOrigin(@Param("assignment") BigInteger assignment, @Param("actor") BigInteger actor,
                                @Param("creator") BigInteger creator);

    /** 仅锁定指定域的到期记录，多实例跳过对方的批次。 */
    @Select("""
            SELECT id FROM iam_authorization_audit WHERE domain=#{domain}
             AND occurred_at<=#{cutoff} ORDER BY occurred_at,id LIMIT #{limit} FOR UPDATE SKIP LOCKED
            """)
    List<BigInteger> lockAudit(@Param("domain") String domain, @Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    /** 逐列复制脱敏数据和原有投递状态。 */
    @Insert("""
            <script>INSERT INTO iam_authorization_audit_archive
               (id,event_id,actor_account_id,actor_member_id,domain,tenant_id,target_type,target_id,change_type,
                safe_before,safe_after,revisions,delegation_id,assignment_id,trace_id,occurred_at,delivered_at,archived_at)
            SELECT id,event_id,actor_account_id,actor_member_id,domain,tenant_id,target_type,target_id,change_type,
                   safe_before,safe_after,revisions,delegation_id,assignment_id,trace_id,occurred_at,delivered_at,#{now}
              FROM iam_authorization_audit WHERE domain=#{domain}
               AND id IN <foreach collection="ids" item="id" open="(" close=")" separator=",">#{id}</foreach>
            </script>
            """)
    int archiveAudit(@Param("domain") String domain, @Param("ids") List<BigInteger> ids, @Param("now") LocalDateTime now);

    /** 清除本事务已经完整复制的本域记录。 */
    @Delete("""
            <script>DELETE FROM iam_authorization_audit WHERE domain=#{domain}
              AND id IN <foreach collection="ids" item="id" open="(" close=")" separator=",">#{id}</foreach>
            </script>
            """)
    int removeArchivedAudit(@Param("domain") String domain, @Param("ids") List<BigInteger> ids);

    /** 归档期从复制时间起算。 */
    @Select("""
            SELECT id FROM iam_authorization_audit_archive WHERE domain=#{domain}
             AND archived_at<=#{cutoff} ORDER BY archived_at,id LIMIT #{limit} FOR UPDATE SKIP LOCKED
            """)
    List<BigInteger> lockExpiredArchive(@Param("domain") String domain, @Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    /** 仅清理本批已锁定并到期的本域归档。 */
    @Delete("""
            <script>DELETE FROM iam_authorization_audit_archive WHERE domain=#{domain}
              AND id IN <foreach collection="ids" item="id" open="(" close=")" separator=",">#{id}</foreach>
            </script>
            """)
    int purgeArchive(@Param("domain") String domain, @Param("ids") List<BigInteger> ids);
}
