package com.ingot.cloud.gateway.filter.auth;

import com.ingot.cloud.gateway.filter.GatewayFilterOrders;
import com.ingot.cloud.gateway.filter.SessionTokenRelayFilter;
import com.ingot.cloud.gateway.filter.auth.internal.BearerJwtPayloadReader;
import com.ingot.cloud.gateway.filter.auth.internal.ReactiveOnlineTokenUserTypeReader;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * 从 Bearer JWT payload 解析用户 ID，并补全 userType 写入 exchange attribute。
 *
 * <p>身份前置 pipeline 第二步（order = {@link GatewayFilterOrders#AUTH_CONTEXT}）：
 * 在 {@link SessionTokenRelayFilter} 将 Session 转为 Bearer 之后、
 * {@link IdentityResolveFilter} 聚合 {@link com.ingot.cloud.gateway.security.ClientIdentity} 之前执行。</p>
 *
 * <h3>行为说明</h3>
 * <ul>
 *     <li>通过 {@link BearerJwtPayloadReader} 读取 claim {@code i}/{@code sid}，不验签</li>
 *     <li>解析成功写入 {@link AuthContextAttributes#USER_ID}</li>
 *     <li>按 sid 查 Redis 会话补 {@link AuthContextAttributes#USER_TYPE}（瘦身 JWT 不含该字段）</li>
 *     <li>无 Bearer / 匿名 / 解析失败时不写入 attribute，不阻断请求</li>
 * </ul>
 *
 * <p>鉴权与 token 有效性由下游 Resource Server 负责；本 Filter 仅提取网关内部限流 / 名单 / 锁定维度。</p>
 *
 * <h3>Pipeline 位置</h3>
 * <pre>
 * SessionTokenRelayFilter → 本 Filter → IdentityResolveFilter → AccountLockFilter → BlacklistFilter
 * </pre>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuthContextRelayFilter implements GlobalFilter, Ordered {

    private final ReactiveOnlineTokenUserTypeReader onlineTokenUserTypeReader;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String authorization = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, "Bearer ".length())) return chain.filter(exchange);
        String sid = BearerJwtPayloadReader.readSid(authorization);
        if (!StringUtils.hasText(sid)) return Mono.error(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED));
        String token = authorization.substring("Bearer ".length()).trim();
        return onlineTokenUserTypeReader.readIdentity(token, sid)
                .switchIfEmpty(Mono.error(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED)))
                .flatMap(identity -> {
                    if (identity.userId() != null) exchange.getAttributes().put(AuthContextAttributes.USER_ID, identity.userId().toString());
                    if (identity.userType() != null) exchange.getAttributes().put(AuthContextAttributes.USER_TYPE, identity.userType());
                    return chain.filter(exchange);
                });
    }

    @Override
    public int getOrder() {
        return GatewayFilterOrders.AUTH_CONTEXT;
    }
}
