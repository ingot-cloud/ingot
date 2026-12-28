package com.ingot.cloud.iam.infrastructure.persistence.entity;

import java.math.BigInteger;
import java.time.LocalDateTime;
import com.baomidou.mybatisplus.annotation.*;
import com.ingot.cloud.iam.domain.organization.MemberStatus;
import com.ingot.framework.data.mybatis.common.crypto.EncryptedField;
import lombok.Getter;
import lombok.Setter;

/**
 * <p>保存租户成员资料和资格，不修改全局凭证。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@Setter
@TableName(value = "iam_tenant_member", autoResultMap = true)
public class IamTenantMemberEntity {
    /** 租户成员 ID。 */
    @TableId(value = "id", type = IdType.INPUT)
    private BigInteger id;

    /** 所属租户 ID。 */
    @TableField("tenant_id")
    private BigInteger tenantId;

    /** 全局账号 ID。 */
    @TableField("account_id")
    private BigInteger accountId;

    /** 组织显示名称。 */
    @TableField("display_name")
    private String displayName;

    /** 组织头像，可空。 */
    @TableField("avatar")
    private String avatar;

    /** 组织通讯录手机号，可空。 */
    @TableField("phone")
    @EncryptedField(searchable = true, tenantRequired = true)
    private String phone;

    /** 持久化检索摘要，不进入接口。 */
    @TableField(value = "phone_idx", select = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String phoneIdx;

    /** 组织通讯录邮箱，可空。 */
    @TableField("email")
    @EncryptedField(searchable = true, tenantRequired = true, ignoreCase = true)
    private String email;

    /** 持久化检索摘要，不进入接口。 */
    @TableField(value = "email_idx", select = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String emailIdx;

    /** 当前租户成员资格。 */
    @TableField("status")
    private MemberStatus status;

    /** 递增成员版本。 */
    @TableField("version")
    private BigInteger version;

    /** 创建时间，UTC。 */
    @TableField("created_at")
    private LocalDateTime createdAt;

    /** 更新时间，UTC。 */
    @TableField("updated_at")
    private LocalDateTime updatedAt;

    /** 有效成员分页同一条 SQL 的总数。保留实体映射以应用手机号和邮箱的租户解密。 */
    @TableField(exist = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Long effectiveTotal;

    /** 合并语句中的请求序号，不入库、不对外输出。 */
    @TableField(exist = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Integer pageSlot;
}
