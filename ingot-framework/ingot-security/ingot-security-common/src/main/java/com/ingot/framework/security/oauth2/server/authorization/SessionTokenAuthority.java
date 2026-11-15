package com.ingot.framework.security.oauth2.server.authorization;

import java.util.Optional;

/**
 * <p>逐请求校验已提交 token 与当前会话/代次/撤销事实的权威端口，不允许正向缓存降级。</p>
 * @author jy
 * @since 1.0.0
 */
@FunctionalInterface
public interface SessionTokenAuthority {
    /**
     * 校验实际 AT 已登记且会话仍有效；明确失效为空，依赖故障抛异常供上层映射 503。
     * @param accessToken 当前请求实际携带的完整 AT
     * @param sid 已通过 JWT 验签解析出的会话标识
     * @return 当前权威身份，不接受仅凭 sid 或内部标记放行
     */
    Optional<OnlineToken> resolveAccessToken(String accessToken, String sid);
}
