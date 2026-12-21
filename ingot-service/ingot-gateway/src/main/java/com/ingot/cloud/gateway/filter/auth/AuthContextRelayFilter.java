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
 * 为网关限流、名单及锁定提供在线核验的身份。未验签的 sid 只用于匹配。
 * Cookie 中继只可消费本次请求对应的 Auth 结果一次。其他 Bearer 走独立在线核验，
 * 缺少 sid 或无权威身份返回 401。下游资源服务仍须独立认证。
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
        var relay = SessionTokenRelayFilter.consume(exchange, token, sid);
        return (relay == null ? onlineTokenUserTypeReader.readIdentity(token, sid) : Mono.just(relay))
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
