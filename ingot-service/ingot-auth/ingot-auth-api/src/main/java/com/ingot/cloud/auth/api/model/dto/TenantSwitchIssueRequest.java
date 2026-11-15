package com.ingot.cloud.auth.api.model.dto;

/**
 * <p>固定来源、目标和预登记结果 sid 的内部签发请求，操作 ID 另由路径传入。</p>
 * @author jy
 * @since 1.0.0
 * @param proof 当前正式会话证明
 * @param tenantId 目标组织
 * @param resultSid 签发前已由 BFF 登记清理的随机结果 sid
 */
public record TenantSwitchIssueRequest(TenantSessionProof proof, String tenantId, String resultSid) {
    /** 隐藏内部 sid 与 token，避免 MVC/Feign 诊断展开敏感数据。 */
    @Override public String toString() { return "TenantSwitchIssueRequest[redacted]"; }
}
