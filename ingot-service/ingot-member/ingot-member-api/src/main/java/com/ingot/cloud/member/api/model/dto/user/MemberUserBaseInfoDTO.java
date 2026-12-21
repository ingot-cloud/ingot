package com.ingot.cloud.member.api.model.dto.user;

import java.io.Serializable;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.ingot.framework.commons.model.iam.AssetFieldNames;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * <p>Description  : MemberUserBaseInfoDTO.</p>
 * <p>Author       : jymot.</p>
 * <p>Date         : 2025/12/01.</p>
 */
@Data
@Schema(description = "会员用户基本信息DTO")
public class MemberUserBaseInfoDTO implements Serializable {
    /**
     * 昵称
     */
    @Schema(description = "昵称")
    private String nickname;

    /**
     * 手机号
     */
    @Schema(description = "手机号")
    @lombok.ToString.Exclude
    private String phone;

    /**
     * 邮件地址
     */
    @Schema(description = "邮箱")
    @lombok.ToString.Exclude
    private String email;

    /**
     * 头像
     */
    @Schema(description = "头像")
    @JsonAlias(AssetFieldNames.AVATAR_UPLOAD_ID)
    @com.fasterxml.jackson.databind.annotation.JsonSerialize(using=com.ingot.framework.commons.model.common.FileRef.Avatar.class)
    private String avatar;
}

