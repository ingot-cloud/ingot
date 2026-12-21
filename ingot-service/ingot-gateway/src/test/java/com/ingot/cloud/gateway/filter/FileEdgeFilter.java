package com.ingot.cloud.gateway.filter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import java.util.concurrent.Semaphore;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * <p>文件控制与预检只接收双向认证代理注入的入口证明，之后沿用正常 BFF 身份链。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
public final class FileEdgeFilter implements GlobalFilter, Ordered {
    // 与 File 组装槽位独立。超额批次在会话中继前退出，避免挤占普通请求的在线核验。
    private static final int BATCH_PERMITS = 8;
    private static final String BATCH_PATH = "/file/v1/thumbnails/batch";
    private static final byte[] THROTTLED = """
            {"code":"FileThrottled","message":"请求过多，请稍后重试","data":null}
            """.getBytes(StandardCharsets.UTF_8);
    private final Semaphore batches = new Semaphore(BATCH_PERMITS);
    private final byte[] secret;
    private final Semaphore reads=new Semaphore(128);
    private final Semaphore writes=new Semaphore(32);

    /** 默认不开放，入口密钥不得与会话密钥共用。 */
    public FileEdgeFilter(@Value("${ingot.file.enabled:false}") boolean enabled,
                          @Value("${ingot.file.edge-secret:}") String value) {
        secret=enabled && value.length()>=32 ? value.getBytes(StandardCharsets.UTF_8) : null;
    }

    @Override public int getOrder() { return GatewayFilterOrders.REQUEST_GLOBAL+1; }

    @Override public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route=exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        if (route==null || !Set.of("fc1-file","fc1-preflight").contains(route.getId())) return chain.filter(exchange);
        var headers=exchange.getRequest().getHeaders();
        String proof=headers.getFirst("X-FC-Edge");
        if (secret==null || proof==null || !MessageDigest.isEqual(secret,proof.getBytes(StandardCharsets.UTF_8))) {
            exchange.getResponse().setStatusCode(HttpStatus.NOT_FOUND);
            return exchange.getResponse().setComplete();
        }
        boolean preflight=route.getId().equals("fc1-preflight");
        String path=exchange.getRequest().getURI().getRawPath();
        if ((preflight && headers.getContentLength()>0) || headers.getContentLength()>65536 || path.contains("%")) {
            exchange.getResponse().setStatusCode(HttpStatus.PAYLOAD_TOO_LARGE);
            return exchange.getResponse().setComplete();
        }
        boolean batch = BATCH_PATH.equals(exchange.getRequest().getPath().pathWithinApplication().value());
        Semaphore pool = batch ? batches : (preflight || path.contains("/uploads") ? writes : reads);
        return Mono.defer(() -> {
            if (!pool.tryAcquire()) {
                var response = exchange.getResponse();
                response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
                response.getHeaders().set(HttpHeaders.RETRY_AFTER, "2");
                response.getHeaders().setCacheControl("private, no-store");
                if (!batch) {
                    return response.setComplete();
                }
                response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                return response.writeWith(Mono.just(response.bufferFactory().wrap(THROTTLED)));
            }
            return Mono.defer(() -> chain.filter(exchange)).doFinally(signal -> pool.release());
        });
    }
}
