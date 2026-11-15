package com.ingot.cloud.auth.api.model.vo;

import java.time.Instant;

/**
 * <p>只在 Auth 与 BFF 之间传递的签发结果，不能作为公开接口响应。</p>
 * @author jy
 * @since 1.0.0
 * @param sid 本次结果会话
 * @param accessToken 新 Access Token
 * @param refreshToken 新 Refresh Token，可能为空
 * @param expiresAt 凭据链绝对截止
 */
public record IssuedOrganizationSession(String sid, String accessToken, String refreshToken, Instant expiresAt) {
    /** 禁止日志展开内部凭据。 */
    @Override public String toString() { return "IssuedOrganizationSession[redacted]"; }
}
