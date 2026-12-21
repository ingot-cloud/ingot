package com.ingot.cloud.gateway.filter;

import java.util.ArrayList;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>超额批次在会话中继前拒绝，不消耗其他读写通道。</p>
 * @author jy
 * @since 1.0.0
 */
class FileEdgeFilterTest {
    private static final String PROOF = "x".repeat(32);
    private static final String BATCH = "/file/v1/thumbnails/batch";
    private final FileEdgeFilter filter = new FileEdgeFilter(true, PROOF);

    @Test
    void throttlesBeforeRelayAndReleasesOnCancelErrorAndSuccess() {
        assertTrue(filter.getOrder() < GatewayFilterOrders.SESSION_RELAY);
        var running = new ArrayList<Disposable>();
        try {
            for (int i = 0; i < 8; i++) {
                running.add(filter.filter(exchange(BATCH), ignored -> Mono.never()).subscribe());
            }
            var extra = exchange(BATCH);
            filter.filter(extra, ignored -> { throw new AssertionError("unexpected relay"); }).block();
            assertEquals(HttpStatus.TOO_MANY_REQUESTS, extra.getResponse().getStatusCode());
            assertEquals("2", extra.getResponse().getHeaders().getFirst("Retry-After"));
            assertTrue(extra.getResponse().getHeaders().getCacheControl().contains("no-store"));
            assertTrue(extra.getResponse().getBodyAsString().block().contains("FileThrottled"));
            allowed("/file/v1/uploads");
            allowed("/file/v1/references/id/download");
            running.removeFirst().dispose();
            assertThrows(IllegalStateException.class,
                    () -> filter.filter(exchange(BATCH), ignored -> { throw new IllegalStateException(); }).block());
            allowed(BATCH);
            allowed(BATCH);
        } finally {
            running.forEach(Disposable::dispose);
        }
    }

    private void allowed(String path) {
        var request = exchange(path);
        filter.filter(request, e -> {
            e.getResponse().setStatusCode(HttpStatus.OK);
            return e.getResponse().setComplete();
        }).block();
        assertEquals(HttpStatus.OK, request.getResponse().getStatusCode());
    }

    private MockServerWebExchange exchange(String path) {
        var request = MockServerWebExchange.from(MockServerHttpRequest.post(path).header("X-FC-Edge", PROOF));
        var route = mock(Route.class);
        when(route.getId()).thenReturn("fc1-file");
        request.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR, route);
        return request;
    }
}
