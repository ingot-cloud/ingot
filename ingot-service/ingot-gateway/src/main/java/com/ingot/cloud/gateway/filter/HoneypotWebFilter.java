package com.ingot.cloud.gateway.filter;

import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.ingot.cloud.gateway.config.GatewayBffProperties;
import com.ingot.cloud.gateway.config.HoneypotProperties;
import com.ingot.cloud.security.api.model.enums.SecurityEventType;
import com.ingot.cloud.security.api.support.HoneypotEventFields;
import com.ingot.framework.commons.constants.HeaderConstants;
import com.ingot.framework.commons.utils.BffOriginPolicy;
import com.ingot.framework.security.recording.model.PublishOutcome;
import com.ingot.framework.security.recording.model.RecordPriority;
import com.ingot.framework.security.recording.model.SecurityEventRecord;
import com.ingot.framework.security.recording.spi.SecurityEventPublisher;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServerRequest;

/**
 * <p>在路由匹配前识别两个管理入口的预留路径，只返回空 404 并限量记录事件。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@ConditionalOnProperty(prefix = "ingot.security.honeypot", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(HoneypotProperties.class)
@RequiredArgsConstructor
public final class HoneypotWebFilter implements WebFilter {
    private static final int REPORTS_PER_SECOND = 10;
    private static final String METRIC = "ingot.security.honeypot.hits";
    private static final String LIMITED = "LIMITED";

    private final HoneypotProperties properties;
    private final GatewayBffProperties registry;
    private final SecurityEventPublisher publisher;
    private final MeterRegistry meters;
    private final long[] publishedAt = new long[REPORTS_PER_SECOND];
    private int next;
    private boolean filled;

    /** 使用 Netty 原始请求，避免框架处理转发头后改变路径、Host 或对端地址。 */
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var request = exchange.getRequest();
        String method = request.getMethod().name();
        if (!properties.enabled() || !HoneypotEventFields.allowsMethod(method)) {
            return chain.filter(exchange);
        }
        Object nativeRequest = ServerHttpRequestDecorator.getNativeRequest(request);
        if (!(nativeRequest instanceof HttpServerRequest inbound)) {
            return chain.filter(exchange);
        }
        String uri = inbound.uri();
        int query = uri.indexOf('?');
        String path = query < 0 ? uri : uri.substring(0, query);
        if (!HoneypotEventFields.allowsPath(path)) {
            return chain.filter(exchange);
        }
        var hosts = inbound.requestHeaders().getAll(HttpHeaders.HOST);
        var app = hosts.size() == 1 ? BffOriginPolicy.match(hosts.getFirst(), registry.getApps()) : null;
        if (app == null) {
            return chain.filter(exchange);
        }

        String outcome;
        try {
            outcome = acquire() ? report(inbound, app.getAppId(), path, method).name() : LIMITED;
        } catch (RuntimeException ignored) {
            outcome = PublishOutcome.FAILED.name();
        }
        try {
            meters.counter(METRIC, "outcome", outcome).increment();
        } catch (RuntimeException ignored) {
            // 指标异常不能改变响应，也不将请求内容写入错误日志。
        }
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatus.NOT_FOUND);
        response.getHeaders().setCacheControl(CacheControl.noStore());
        return response.setComplete();
    }

    private PublishOutcome report(HttpServerRequest inbound, String appId, String path, String method) {
        var type = SecurityEventType.HONEYPOT_HIT;
        return publisher.publish(SecurityEventRecord.builder()
                .sourceModule(HoneypotEventFields.SOURCE_MODULE)
                .eventType(type.getCode()).eventCategory(type.getCategory().getCode())
                .occurredAt(Instant.now()).priority(RecordPriority.BEST_EFFORT)
                .appId(appId).requestUri(path).clientIp(clientIp(inbound))
                .extension(Map.of(HoneypotEventFields.METHOD, method)).build());
    }

    private String clientIp(HttpServerRequest inbound) {
        if (!(inbound.connectionRemoteAddress() instanceof InetSocketAddress peer) || peer.isUnresolved()) {
            return null;
        }
        String address = HoneypotEventFields.ip(peer.getAddress().getHostAddress());
        if (address == null || !properties.trustedProxies().contains(address)) {
            return address;
        }
        var headers = inbound.requestHeaders().getAll(HeaderConstants.X_REAL_IP);
        String forwarded = headers.size() == 1 ? HoneypotEventFields.ip(headers.getFirst()) : null;
        return forwarded != null ? forwarded : address;
    }

    // 全实例共享一个定长滑动窗口。只在预留路径上竞争，不按客户端分配内存。
    private synchronized boolean acquire() {
        long now = meters.config().clock().monotonicTime();
        if (filled && now - publishedAt[next] < TimeUnit.SECONDS.toNanos(1)) {
            return false;
        }
        publishedAt[next] = now;
        next = (next + 1) % REPORTS_PER_SECOND;
        filled |= next == 0;
        return true;
    }
}
