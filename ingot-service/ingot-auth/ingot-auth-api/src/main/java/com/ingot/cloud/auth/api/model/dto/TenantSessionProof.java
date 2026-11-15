package com.ingot.cloud.auth.api.model.dto;

import java.time.Instant;

/**
 * <p>BFF 从正式会话构造的当前 token 证明，不能由浏览器提交或写入日志。</p>
 * @author jy
 * @since 1.0.0
 * @param accessToken 服务端保存的当前 Access Token
 * @param sid BFF 绑定的会话 ID，必须与验签结果一致
 * @param userId BFF 绑定的账号
 * @param tenantId BFF 绑定的当前租户
 * @param clientId 当前应用注册的客户端
 * @param notAfter BFF 正式会话绝对截止
 */
public record TenantSessionProof(String accessToken, String sid, Long userId, String tenantId,
        String clientId, Instant notAfter) {
    /** 防止内部请求被意外输出为凭证日志。 */
    @Override public String toString() { return "TenantSessionProof[redacted]"; }
}
