package com.ingot.framework.commons.model.bff;

import lombok.Data;
import lombok.ToString;

/**
 * <p>仅允许BFF/Gateway经内部认证通道发送的账本命令，正式身份仍由Auth校验。</p>
 * @author jy
 * @since 1.0.0
 */
@Data
@ToString(onlyExplicitlyIncluded = true)
public class BffLedgerCommand {
    /** 命令用途，不能由浏览器转发。 */
    @jakarta.validation.constraints.NotNull
    private BffLedgerAction action;
    /** 可信应用，Auth还需核对注册关系。 */
    private String appId;
    /** 命令主键，可能为Cookie值，不得记录日志。 */
    private String id;
    /** HttpOnly绑定Cookie值。 */
    private String bindingId;
    /** 新建绑定。 */
    private AuthBinding binding;
    /** 固定来源的服务端事务。 */
    private LoginTransaction transaction;
    /** 候选或待确认的内部正式会话。 */
    private BffSession session;
    /** 条件推进所需原业务版本。 */
    private long expectedVersion;
    /** 条件推进所需原阶段。 */
    private BffLoginStage expectedStage;
    /** 来源正式Cookie，不能替换成请求稍后取得的新身份。 */
    private String oldSessionId;
    /** 请求创建时捕获的公开上下文版本。 */
    private String contextVersion;
    /** 是否在核对真实Cookie/指纹后确认交付。 */
    private boolean confirmDelivery;
    /** 经网关解析的真实客户端IP。 */
    private String clientIp;
    /** 实际请求User-Agent。 */
    private String userAgent;
    /** 实际设备指纹，仅配置设备模式时使用。 */
    private String deviceFingerprint;
}
