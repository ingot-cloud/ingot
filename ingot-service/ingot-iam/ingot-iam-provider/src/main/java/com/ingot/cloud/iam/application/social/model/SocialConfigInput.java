package com.ingot.cloud.iam.application.social.model;

import java.io.Serial;
import java.time.LocalDateTime;
import com.ingot.framework.commons.model.enums.CommonStatusEnum;
import com.ingot.framework.commons.model.enums.SocialTypeEnum;
import com.ingot.framework.core.utils.validation.Group;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.io.Serializable;
import lombok.Data;

/**
 * <p>承载SocialConfig维护输入，沿用既有字段及校验语义。
 * </p>
 * @author jy
 * @since 1.0.0
 */
@Data
public class SocialConfigInput implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * ID
     */
    @NotNull(message = "{Common.IDNonNull}", groups = {Group.Update.class, Group.Delete.class})
    private Long id;

    /**
     * 现有列表的租户筛选条件，平台新增和普通编辑不使用该字段设置归属。
     */
    private Long tenantId;

    /**
     * App ID
     */
    @NotBlank(message = "{SysSocialDetails.appId}", groups = Group.Create.class)
    private String appId;

    /**
     * App Secret
     */
    @NotBlank(message = "{SysSocialDetails.appSecret}", groups = Group.Create.class)
    @com.fasterxml.jackson.annotation.JsonSetter(nulls = com.fasterxml.jackson.annotation.Nulls.FAIL)
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    @lombok.ToString.Exclude
    private String appSecret;

    /**
     * 重定向地址
     */
    private String redirectUrl;

    /**
     * 社交名称
     */
    private String name;

    /**
     * 类型
     */
    @NotNull(message = "{SysSocialDetails.type}", groups = Group.Create.class)
    private SocialTypeEnum type;

    /**
     * 状态, 0:正常，9:禁用
     */
    private CommonStatusEnum status;

    /**
     * 创建日期
     */
    private LocalDateTime createdAt;

    /**
     * 更新日期
     */
    private LocalDateTime updatedAt;

    /**
     * 删除日期
     */
    private LocalDateTime deletedAt;

}
