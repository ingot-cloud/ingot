package com.ingot.framework.commons.model.security;

import java.util.Map;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * <p>IAM 与 Auth 共用的密码存储切换阶段。新装直接使用账号状态。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum PasswordStorageMode {
    /** 旧表判定，账号状态只用于对照。 */
    SHADOW("SHADOW"),
    /** 账号判定，继续同步旧表。 */
    MIRROR("MIRROR"),
    /** 只读写账号状态。 */
    TARGET("TARGET");

    /** 两端使用同一属性和首装缺省值。 */
    public static final String PROPERTY = "${ingot.security.password-storage:TARGET}";

    @JsonValue
    @EnumValue
    private final String value;
    private static final Map<String, PasswordStorageMode> BY_VALUE = EnumUtils.index(values(), PasswordStorageMode::getValue);

    /** 配置必须精确匹配，未知阶段不可静默切读。 */
    @JsonCreator
    public static PasswordStorageMode getEnum(String value) {
        return EnumUtils.require(BY_VALUE, value);
    }

    /** 是否由旧表判定登录和宽限。 */
    public boolean legacyAdmission() { return this == SHADOW; }

    /** 是否仍需维持旧表写入。 */
    public boolean mirrorLegacy() { return this != TARGET; }
}
