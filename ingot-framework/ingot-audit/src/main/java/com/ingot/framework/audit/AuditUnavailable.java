package com.ingot.framework.audit;

/**
 * <p>中心请求失败，来源服务映射为可重试的查询故障，不暴露内部地址或凭据。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class AuditUnavailable extends RuntimeException {
    /** 使用固定错误，禁止写入传输内容。 */
    public AuditUnavailable() {
        super("审计服务暂时不可用");
    }
}
