package com.ingot.cloud.iam.infrastructure.persistence.mapper;

import org.apache.ibatis.annotations.Update;
import java.math.BigInteger;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.ingot.cloud.iam.infrastructure.persistence.IamPersistence;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamAccountEntity;
import com.ingot.framework.data.mybatis.common.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * <p>映射iam_account，由 IAM Repository 显式限定归属，不应用旧租户及权限语义。</p>
 * @author jy
 * @since 1.0.0
 * @apiNote 仅持久化 Repository 使用，租户操作必须在 Wrapper 或具名 SQL 中绑定可信 tenantId。
 */
@Mapper
@InterceptorIgnore(tenantLine = IamPersistence.EXPLICIT_BOUNDARY, dataPermission = IamPersistence.EXPLICIT_BOUNDARY)
public interface IamAccountMapper extends BaseMapper<IamAccountEntity> {
    /**
     * 锁定启用且未删除的账号，调用方须处于事务中。
     * @param id 已验证的全局账号 ID
     * @return 命中的账号 ID，不存在时为空
     */
    @Select("SELECT id FROM iam_account WHERE id=#{id} AND enabled=TRUE AND deleted_at IS NULL FOR UPDATE")
    BigInteger lockActive(@Param("id") BigInteger id);

    /** 按账号主键只锁定并读取版本，失败计数不需要加载密码和联系资料。 */
    @Select("SELECT version FROM iam_account WHERE id=#{id} AND deleted_at IS NULL FOR UPDATE")
    BigInteger lockVersion(@Param("id") long id);

    /** 账号锁内使用当前读，避免覆盖刚提交的待锁定状态。 */
    @Select("SELECT pending_auto_lock_id FROM fw_security_account_lock_state "
            + "WHERE user_id=#{id} AND user_type='0' FOR UPDATE")
    String pendingAutoLock(@Param("id") long id);

    /**
     * 锁定未删除账号，调用方须处于事务中。
     *
     * @param id 已验证的全局账号 ID
     * @return 命中的账号，不存在时为空
     */
    @Select("SELECT * FROM iam_account WHERE id=#{id} AND deleted_at IS NULL FOR UPDATE")
    IamAccountEntity lock(@Param("id") BigInteger id);

    /** 独立投影，不读取哈希与个人资料。恢复允许确认已软删除账号的未决项。 */
    @Select("SELECT id, enabled, deleted_at, must_change_password, password_changed_at, password_grace_state "
            + "FROM iam_account WHERE id=#{id} FOR UPDATE")
    IamAccountEntity lockPassword(@Param("id") long id);

    @Select("SELECT COALESCE(CAST(password_grace_state AS CHAR),'') FROM iam_account WHERE id=#{id} AND password_changed_at=#{changed}")
    String graceState(@Param("id") long id, @Param("changed") java.time.LocalDateTime changed);

    @Select("SELECT COUNT(*) FROM fw_security_account_lock_state WHERE user_id=#{id} AND user_type='0' "
            + "AND (pending_auto_lock_id IS NOT NULL OR locked=1) FOR UPDATE")
    int blocked(@Param("id") long id);

    @Update("UPDATE iam_account SET password_grace_state=#{json} WHERE id=#{id}")
    int saveGrace(@Param("id") long id, @Param("json") String json);

    @Update("UPDATE fw_security_password_expiration SET grace_login_remaining=grace_login_remaining-1 "
            + "WHERE user_id=#{id} AND grace_login_remaining>0")
    int consumeLegacy(@Param("id") long id);

    @Select("SELECT grace_login_remaining FROM fw_security_password_expiration WHERE user_id=#{id} FOR UPDATE")
    Integer legacyRemaining(@Param("id") long id);

    /** 兼容期从账号的 UTC 时刻重建旧行，避免两次取时。 */
    @Update("""
            INSERT INTO fw_security_password_expiration
              (user_id,last_changed_at,expires_at,force_change,grace_login_remaining,next_warning_at)
            SELECT id, DATE_FORMAT(password_changed_at,'%Y-%m-%d %H:%i:%s'),
              IF(#{days}>0, TIMESTAMPADD(DAY,#{days},DATE_FORMAT(password_changed_at,'%Y-%m-%d %H:%i:%s')),NULL), must_change_password, #{remaining},
              IF(#{days}>0, TIMESTAMPADD(DAY,#{days}-#{warning},DATE_FORMAT(password_changed_at,'%Y-%m-%d %H:%i:%s')),NULL)
            FROM iam_account WHERE id=#{id}
            ON DUPLICATE KEY UPDATE last_changed_at=VALUES(last_changed_at), expires_at=VALUES(expires_at),
              force_change=VALUES(force_change), grace_login_remaining=VALUES(grace_login_remaining),
              next_warning_at=VALUES(next_warning_at)
            """)
    int mirrorPassword(@Param("id") long id, @Param("days") int days,
                       @Param("warning") int warning, @Param("remaining") int remaining);
}
