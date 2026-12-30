package com.ingot.framework.commons.model.security;

/**
 * <p>Auth 与 IAM 的首装约束，拒绝旧配置误入账号准入路径。</p>
 * @author jy
 * @since 1.0.0
 */
public final class PasswordStorageMode {
    private PasswordStorageMode() {}

    /** 两端使用同一属性和首装缺省值。 */
    public static final String PROPERTY = "${ingot.security.password-storage:TARGET}";

    /** 账号是唯一的管理端密码状态来源。 */
    public static void requireTarget(String mode) {
        if (!"TARGET".equals(mode)) throw new IllegalArgumentException("password-storage must be TARGET");
    }
}
