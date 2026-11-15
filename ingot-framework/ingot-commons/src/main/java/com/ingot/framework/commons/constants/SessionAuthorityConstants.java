package com.ingot.framework.commons.constants;

/**
 * <p>账本内部认证接口的固定路径，不向浏览器新增授权入口。</p>
 * @author jy
 * @since 1.0.0
 */
public final class SessionAuthorityConstants {
    /** BFF绑定、代次及操作事务。 */
    public static final String BFF_COMMAND = "/inner/session-authority/bff-command";
    /** 实际AT与会话的逐请求权威验证。 */
    public static final String RESOLVE_ACCESS = "/inner/session-authority/access";
    /** 内部调用者密钥标识，不是用户身份。 */
    public static final String KEY_ID_HEADER = "In-Authority-Key-Id";
    /** UTC ISO-8601服务请求签名时间。 */
    public static final String SIGNED_AT_HEADER = "In-Authority-Signed-At";
    /** 绑定方法、路径和请求语义的服务HMAC，不替代用户token。 */
    public static final String SIGNATURE_HEADER = "In-Authority-Signature";
    /** 签名可接受的时钟窗口，操作自身仍有独立幂等及截止校验。 */
    public static final long SIGNATURE_WINDOW_SECONDS = 30;
    private SessionAuthorityConstants() { }
}
