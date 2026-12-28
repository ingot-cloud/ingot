package com.ingot.cloud.iam.infrastructure.persistence.entity;

import java.math.BigInteger;
import java.time.LocalDateTime;
import com.baomidou.mybatisplus.annotation.*;
import com.ingot.framework.data.mybatis.common.crypto.EncryptedField;
import lombok.Getter;
import lombok.Setter;

/**
 * <p>保存全局账号持久化字段，不承载成员资料或权限。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@Setter
@TableName(value = "iam_account", autoResultMap = true)
public class IamAccountEntity {
    /** 全局账号 ID。 */
    @TableId(value = "id", type = IdType.INPUT)
    private BigInteger id;

    /** 登录名。 */
    @TableField("username")
    @EncryptedField(searchable = true)
    private String username;

    /** 持久化检索摘要，不进入接口。 */
    @TableField(value = "username_idx", select = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String usernameIdx;

    /** 凭证哈希，仅内部认证读取。 */
    @TableField("password_hash")
    private String passwordHash;

    /** 全局登录手机号，可空。 */
    @TableField("phone")
    @EncryptedField(searchable = true)
    private String phone;

    /** 持久化检索摘要，不进入接口。 */
    @TableField(value = "phone_idx", select = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String phoneIdx;

    /** 全局邮箱，可空。 */
    @TableField("email")
    @EncryptedField(searchable = true, ignoreCase = true)
    private String email;

    /** 持久化检索摘要，不进入接口。 */
    @TableField(value = "email_idx", select = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String emailIdx;

    /** 全局启用状态。 */
    @TableField("enabled")
    private Boolean enabled;

    /** 是否必须修改密码。 */
    @TableField("must_change_password")
    private Boolean mustChangePassword;

    /** 最近改密时间，UTC。 */
    @TableField("password_changed_at")
    private LocalDateTime passwordChangedAt;

    /** 独立更新，不随账号资料回写，不暴露给接口。 */
    @TableField(value = "password_grace_state", select = false, updateStrategy = FieldStrategy.NEVER)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String passwordGraceState;

    /** 最近登录时间，UTC。 */
    @TableField("last_login_at")
    private LocalDateTime lastLoginAt;

    /** 递增配置版本，不使用旧时间戳乐观锁插件。 */
    @TableField("version")
    private BigInteger version;

    /** 创建时间，UTC。 */
    @TableField("created_at")
    private LocalDateTime createdAt;

    /** 更新时间，UTC。 */
    @TableField("updated_at")
    private LocalDateTime updatedAt;

    /** 软删除时间，UTC；为空表示未删除。 */
    @TableField("deleted_at")
    private LocalDateTime deletedAt;

}
