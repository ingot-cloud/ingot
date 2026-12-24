package com.ingot.framework.audit;

/**
 * <p>业务审计的部署模式。服务异常时禁止自动切换。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public enum AuditMode {
    OFF, LOCAL, CENTRAL;

    /** 仅供 BFF 核对本次查询使用的实际存储，切换过程中禁止混读。 */
    public static final String RESPONSE_HEADER = "X-Ingot-Audit-Mode";
}
