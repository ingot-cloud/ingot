package com.ingot.framework.commons.constants;

/**
 * <p>跨库账号安全变更的稳定内部路径和安全错误，不携带凭据或数据库细节。</p>
 * @author jy
 * @since 1.0.0
 */
public final class SecurityMutationConstants {
    /** IAM请求Auth持久阻断。 */
    public static final String BLOCK_PATH = "/inner/security-mutations/block";
    /** Auth只读查询IAM本地事务结果。 */
    public static final String RESULT_PATH = "/inner/security-mutations/result";
    /** 仅允许 Auth 对已完成的原任务提交声明。 */
    public static final String CONFIRM_PATH = "/inner/security-mutations/confirm";
    /** 安全依赖或结果不确定的公开错误码。 */
    public static final String UNAVAILABLE_CODE = "SECURITY_MUTATION_UNAVAILABLE";
    /** 不包含内部标识的统一提示。 */
    public static final String UNAVAILABLE_MESSAGE = "安全状态暂不可用，请稍后重试";
    private SecurityMutationConstants() { }
}
