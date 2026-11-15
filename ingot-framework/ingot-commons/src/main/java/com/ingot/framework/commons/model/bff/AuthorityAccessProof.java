package com.ingot.framework.commons.model.bff;

/**
 * <p>逐请求权威认证使用实际AT与已验签sid，不接受客户端账号或权限。</p>
 * @param accessToken 实际完整AT，仅内部传递
 * @param sid JWT验签后取得的会话标识
 * @author jy
 * @since 1.0.0
 */
public record AuthorityAccessProof(String accessToken, String sid) {
    /** 默认诊断不输出凭据或sid。 */
    @Override public String toString() { return "AuthorityAccessProof[redacted]"; }
}
