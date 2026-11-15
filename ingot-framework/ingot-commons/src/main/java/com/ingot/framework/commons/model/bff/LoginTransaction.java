package com.ingot.framework.commons.model.bff;

import lombok.Data;
import java.util.List;
import com.ingot.framework.commons.model.bff.BffLoginStage;
import com.ingot.framework.commons.model.bff.BffTransactionKind;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.common.TenantMainDTO;
import lombok.ToString;

/**
 * <p>
 * LoginTransaction 的服务端状态，不直接序列化到浏览器。
 * </p>
 *
 * @author jy
 * @since 1.0.0
 */
@Data
@ToString(onlyExplicitlyIncluded = true)
public class LoginTransaction {

    /** 事务用途；旧数据没有此字段时保持密码登录语义。 */
    private BffTransactionKind kind = BffTransactionKind.LOGIN;

    /** 切换时固定的来源正式会话。 */
    private String sourceSessionId;

    /** 来源 Auth sid，不能由浏览器指定。 */
    private String sourceSid;

    /** 来源公开上下文版本。 */
    private String sourceContextVersion;

    /** 创建时固定的Auth登录上下文，仅服务端。 */
    private String sourceRootId;

    /** 创建时固定的组织代次。 */
    private long sourceGeneration;

    /** 创建时绑定的重新登录/退出代次。 */
    private long sourceBindingEpoch;

    /** 创建时固定的来源指纹及来源模式，用于事务读取和恢复核对。 */
    private String sourceFingerprint;

    /** 来源指纹计算模式，不能逐请求降级。 */
    private com.ingot.framework.commons.model.bff.BffFingerprintMode sourceFingerprintMode;

    /** 来源已认证账号。 */
    private Long sourceUserId;

    /** 创建时固定的目标租户。 */
    private String targetTenantId;

    /** 签发前预登记的结果 sid，即使 Auth 丢回包也可可靠撤销。 */
    private String issuedSid;

    /** 随机事务。 */
    private String transactionId;

    /** 可信应用。 */
    private String appId;

    /** 固定授权域。 */
    private AuthorizationDomain domain;

    /** 创建时的唯一浏览器绑定。 */
    private String bindingId;

    /** 服务端状态。 */
    private BffLoginStage stage;

    /** CAS 栅栏版本；每次写入递增。 */
    private long version;

    /** UTC 秒数的硬截止。 */
    private long expiresAt;

    /** Auth 真实认证窗口截止秒数。 */
    private long authenticationExpiresAt;

    /** 当前执行租约截止秒数，不接管重做授权。 */
    private long leaseUntil;

    /** PKCE verifier，仅服务端。 */
    private String codeVerifier;

    /** OAuth state，仅服务端。 */
    private String state;

    /** Auth SecurityContext Cookie，仅服务端。 */
    private String authCookie;

    /** 待选择的原始候选。 */
    private List<TenantMainDTO> allows;

    /** 已提交的正式会话引用，仅服务端。 */
    private String resultSessionId;

    /** 本次结果交付/恢复的截止秒数。 */
    private long recoveryExpiresAt;

}
