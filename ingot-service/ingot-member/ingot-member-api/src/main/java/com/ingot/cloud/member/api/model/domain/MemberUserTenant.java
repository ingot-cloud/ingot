package com.ingot.cloud.member.api.model.domain;

import java.io.Serial;
import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.ingot.framework.data.mybatis.common.model.BaseModel;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * <p>
 *
 * </p>
 *
 * @author jymot
 * @since 2025-11-29
 */
@Getter
@Setter
@ToString
@TableName("member_user_tenant")
public class MemberUserTenant extends BaseModel<MemberUserTenant> {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * ID
     */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /**
     * 用户ID
     */
    private Long userId;

    /**
     * 租户ID
     */
    private Long tenantId;

    /**
     * 是否为主要租户
     */
    private Boolean main;

    /**
     * 租户名称
     */
    @TableField("`name`")
    private String name;

    /**
     * 头像
     */
    @com.fasterxml.jackson.databind.annotation.JsonSerialize(using=com.ingot.framework.commons.model.common.FileRef.Avatar.class)
    private String avatar;

    /**
     * 创建时间
     */
    private LocalDateTime createdAt;
}
