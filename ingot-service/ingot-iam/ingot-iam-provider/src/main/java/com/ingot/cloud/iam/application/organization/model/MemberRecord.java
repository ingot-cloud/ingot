package com.ingot.cloud.iam.application.organization.model;

import com.ingot.cloud.iam.domain.organization.MemberDepartmentView;
import com.ingot.cloud.iam.domain.organization.MemberStatus;
import com.ingot.cloud.iam.domain.organization.MemberTimeFields;
import com.ingot.cloud.iam.domain.policy.MemberFieldKey;

import java.time.Instant;
import java.util.*;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import com.ingot.framework.commons.annotation.field.FieldBinding;
import com.ingot.framework.commons.annotation.field.PublicField;
import jakarta.validation.constraints.*;

/**
 * <p>返回经字段策略处理的成员资料，隐藏字段以空引用省略，脱敏字段只携带脱敏值。</p>
 *
 * @author jy
 * @since 1.0.0
 * @param id 成员 ID，不是账号 ID
 * @param displayName 可见显示名称；隐藏时省略
 * @param avatar 可见头像文件引用；隐藏时省略
 * @param phone 当前域联系手机号；可能已脱敏，隐藏时省略，不回退到全局账号
 * @param email 当前域联系邮箱；可能已脱敏，隐藏时省略，不回退到全局账号
 * @param username 已关联全局账号的登录名；平台成员填写，租户成员省略
 * @param loginPhone 已关联全局账号的登录手机号；可空，不是当前域联系手机号
 * @param status 该域的成员资格
 * @param departments 仅包含可见部门关系；平台成员为空数组
 * @param joinedAt 详情的首次加入时间，UTC；列表省略
 * @param lastLoginAt 详情的账号最近成功登录时间，UTC；包含平台及组织身份，无记录时省略
 * @param updatedAt 详情的成员记录更新时间，UTC；不代表最后活跃时间
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "返回经字段策略处理的成员资料，隐藏字段以空引用省略，脱敏字段只携带脱敏值")
public record MemberRecord(
        @NotBlank @Schema(description = "成员 ID，不是账号 ID", requiredMode = Schema.RequiredMode.REQUIRED)
        @PublicField
        String id,
         @Schema(description = "可见显示名称；隐藏时省略")
        @FieldBinding(key = MemberFieldKey.VALUE_DISPLAY_NAME) String displayName,
         @Schema(description = "可见头像文件引用；隐藏时省略")
        @FieldBinding(key = MemberFieldKey.VALUE_AVATAR) String avatar,
         @Schema(description = "当前域联系手机号；可能已脱敏，隐藏时省略")
        @FieldBinding(key = MemberFieldKey.VALUE_PHONE) String phone,
         @Schema(description = "当前域联系邮箱；可能已脱敏，隐藏时省略")
        @FieldBinding(key = MemberFieldKey.VALUE_EMAIL) String email,
         @Schema(description = "已关联全局账号的登录名；平台成员填写，租户成员省略")
        @PublicField
        String username,
        @Schema(description = "已关联全局账号的登录手机号；可空，不是当前域联系手机号")
        @PublicField
        String loginPhone,
        @NotNull @Schema(description = "该域的成员资格", requiredMode = Schema.RequiredMode.REQUIRED)
        @PublicField
        MemberStatus status,
        @NotNull @Schema(description = "仅包含可见部门关系；平台成员为空数组", requiredMode = Schema.RequiredMode.REQUIRED)
        @PublicField
        List<@NotNull @Valid MemberDepartmentView> departments,
        @Schema(description = "成员首次加入时间，UTC；仅详情填写", accessMode = Schema.AccessMode.READ_ONLY)
        @FieldBinding(key = MemberTimeFields.JOINED_AT) Instant joinedAt,
        @Schema(description = "账号最近成功登录时间，UTC；包含平台及组织身份，仅详情填写", accessMode = Schema.AccessMode.READ_ONLY)
        @FieldBinding(key = MemberTimeFields.LAST_LOGIN_AT) Instant lastLoginAt,
        @Schema(description = "成员记录更新时间，UTC；仅详情填写，不代表最后活跃时间", accessMode = Schema.AccessMode.READ_ONLY)
        @FieldBinding(key = MemberTimeFields.UPDATED_AT) Instant updatedAt) {
    /** 只用于待裁剪的原始行。可见空头像由 FileRef 写成 JSON null，策略隐藏的 null 则省略整键。 */
    public static String avatarColumn(String refId) {
        return Objects.toString(refId, "");
    }


    /**
     * 构造不携带详情时间的成员投影，供列表响应使用。
     */
    public MemberRecord(String id, String displayName, String avatar, String phone, String email, String username,
                        MemberStatus status, List<MemberDepartmentView> departments) {
        this(id, displayName, avatar, phone, email, username, null, status, departments, null, null, null);
    }

    /**
     * 构造携带详情时间、但不含登录手机号的成员投影。
     */
    public MemberRecord(String id, String displayName, String avatar, String phone, String email, String username,
                        MemberStatus status, List<MemberDepartmentView> departments, Instant joinedAt,
                        Instant lastLoginAt, Instant updatedAt) {
        this(id, displayName, avatar, phone, email, username, null, status, departments, joinedAt, lastLoginAt,
                updatedAt);
    }

    /**
     * 复制输出集合，避免外部修改改变已经计算的响应视图；必填空引用由校验拒绝。
     */
    public MemberRecord {
        if (departments != null) {
            departments = Collections.unmodifiableList(new ArrayList<>(departments));
        }
    }
}
