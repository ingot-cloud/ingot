package com.ingot.cloud.gateway.filter;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import com.ingot.cloud.gateway.config.HoneypotProperties;
import com.ingot.framework.security.recording.model.PublishOutcome;
import com.ingot.framework.security.recording.model.RecordPriority;
import com.ingot.framework.security.recording.model.SecurityEventRecord;
import com.ingot.framework.security.recording.spi.SecurityEventPublisher;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import com.ingot.cloud.gateway.config.GatewayBffProperties;
import io.netty.handler.codec.http.HttpMethod;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.server.adapter.ForwardedHeaderTransformer;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>使用真实回环 Netty 和框架转发头转换器验证无业务路由的蜜罐请求。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class HoneypotWebFilterTest {
    private static final String PLATFORM = "127.0.0.1:8443";
    private static final String TENANT = "127.0.0.1:9443";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final List<SecurityEventRecord> hits = new CopyOnWriteArrayList<>();
    private final MockClock clock = new MockClock();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    private DisposableServer server;
    private HttpClient client;

    private void start(boolean enabled, Set<String> trusted, SecurityEventPublisher publisher) {
        var filter = new HoneypotWebFilter(new HoneypotProperties(enabled, trusted),
                BffAppContextFilterTest.properties(), publisher, meters);
        var handler = WebHttpHandlerBuilder.webHandler(exchange -> {
            exchange.getResponse().setStatusCode(HttpStatus.NO_CONTENT);
            return exchange.getResponse().setComplete();
        }).forwardedHeaderTransformer(new ForwardedHeaderTransformer()).filter(filter).build();
        server = HttpServer.create().host("127.0.0.1").port(0)
                .handle(new ReactorHttpHandlerAdapter(handler)).bindNow(TIMEOUT);
        client = HttpClient.create().host("127.0.0.1").port(server.port());
    }

    @AfterEach
    void close() {
        if (server != null) {
            server.disposeNow();
        }
        meters.close();
    }

    private Mono<Integer> send(String host, HttpMethod method, String uri, String ip) {
        return client.headers(h -> h.set("Host", host).set("X-Real-IP", ip)
                .set("X-Forwarded-For", "192.0.2.90").set("X-Forwarded-Host", TENANT)
                .set("X-Forwarded-Prefix", "/changed").set("In-Inner-Bff-App-Id", "forged")
                .set("Cookie", "test=private").set("Authorization", "synthetic"))
                .request(method).uri(uri).send((request, out) -> method == HttpMethod.POST
                        ? out.sendString(Mono.just("private")) : out)
                .responseSingle((response, body) -> body.asString().defaultIfEmpty("").map(text -> {
                    if (response.status().code() == 404) {
                        assertEquals("", text);
                        assertEquals("no-store", response.responseHeaders().get("Cache-Control"));
                        assertFalse(response.responseHeaders().contains("Set-Cookie"));
                    }
                    return response.status().code();
                }));
    }

    private PublishOutcome capture(SecurityEventRecord hit) {
        hits.add(hit);
        return PublishOutcome.ACCEPTED;
    }

    @Test
    void capturesOnlySafeFieldsOnRegisteredEntrances() {
        start(true, Set.of(), this::capture);
        assertEquals(404, send(PLATFORM, HttpMethod.POST, "/.env?secret=private", "192.0.2.3").block(TIMEOUT));
        assertEquals(404, send(TENANT, HttpMethod.HEAD, "/.git/config", "192.0.2.2").block(TIMEOUT));
        assertEquals(404, send(TENANT, HttpMethod.GET, "/wp-login.php", "bad").block(TIMEOUT));
        assertEquals(404, send(PLATFORM, HttpMethod.GET, "/phpmyadmin/index.php", "bad").block(TIMEOUT));
        assertEquals(4, hits.size());
        assertEquals("tenant-admin", hits.get(1).getAppId());
        var hit = hits.getFirst();
        assertEquals("platform-admin", hit.getAppId());
        assertEquals("127.0.0.1", hit.getClientIp());
        assertEquals("/.env", hit.getRequestUri());
        assertEquals("GATEWAY", hit.getSourceModule());
        assertEquals("ACCESS", hit.getEventCategory());
        assertEquals("HONEYPOT_HIT", hit.getEventType());
        assertEquals(RecordPriority.BEST_EFFORT, hit.getPriority());
        assertEquals(Map.of("method", "POST"), hit.getExtension());
        assertNull(hit.getUserAgent());
        assertNull(hit.getSessionId());
        assertFalse(hit.toString().contains("private"));
    }

    @Test
    void leavesLoginOtherPathsMethodsAndUnregisteredHostsAlone() {
        start(true, Set.of(), this::capture);
        for (String path : List.of("/.ENV", "/.env/", "/%2eenv", "/.env;x=1", "/other", "/vc/check",
                "/bff/auth/platform/login", "/bff/auth/tenant/login", "/security/platform/security/policy/honeypot-events")) {
            assertEquals(204, send(PLATFORM, HttpMethod.POST, path, "192.0.2.6").block(TIMEOUT), path);
        }
        assertEquals(204, send(PLATFORM, HttpMethod.OPTIONS, "/.env", "bad").block(TIMEOUT));
        assertEquals(204, send("other.example", HttpMethod.GET, "/.env", "bad").block(TIMEOUT));
        assertTrue(hits.isEmpty());
    }

    @Test
    void registersOnlyWhenExplicitlyEnabled() {
        var runner = new ApplicationContextRunner().withUserConfiguration(HoneypotWebFilter.class);
        runner.run(context -> assertTrue(context.getBeansOfType(HoneypotWebFilter.class).isEmpty()));
        runner.withPropertyValues("ingot.security.honeypot.enabled=false")
                .run(context -> assertTrue(context.getBeansOfType(HoneypotWebFilter.class).isEmpty()));
        runner.withBean(GatewayBffProperties.class, BffAppContextFilterTest::properties)
                .withBean(SecurityEventPublisher.class, () -> this::capture)
                .withBean(SimpleMeterRegistry.class, () -> meters)
                .withPropertyValues("ingot.security.honeypot.enabled=true",
                        "ingot.security.honeypot.trusted-proxies[0]=2001:db8:0:0:0:0:0:1")
                .run(context -> {
                    assertNotNull(context.getBean(HoneypotWebFilter.class));
                    assertEquals(Set.of("2001:db8::1"), context.getBean(HoneypotProperties.class).trustedProxies());
                });
    }

    @Test
    void disabledPassesThrough() {
        start(false, Set.of(), this::capture);
        assertEquals(204, send(TENANT, HttpMethod.GET, "/.env", "bad").block(TIMEOUT));
        assertTrue(hits.isEmpty());
    }

    @Test
    void trustsOnlyOneLiteralFromConfiguredPeer() {
        assertThrows(IllegalArgumentException.class, () -> new HoneypotProperties(true, Set.of("localhost")));
        start(true, Set.of("127.0.0.1"), this::capture);
        for (String ip : List.of("2001:db8::1", "192.0.2.2,192.0.2.3", "example.org")) {
            assertEquals(404, send(PLATFORM, HttpMethod.GET, "/.env", ip).block(TIMEOUT));
        }
        assertEquals(List.of("2001:db8::1", "127.0.0.1", "127.0.0.1"),
                hits.stream().map(SecurityEventRecord::getClientIp).toList());
    }

    @Test
    void limitsAcrossEntrancesAndIgnoresReportingFailures() {
        start(true, Set.of(), hit -> {
            hits.add(hit);
            if (hit.getAppId().equals("tenant-admin")) {
                throw new IllegalStateException("unavailable");
            }
            return PublishOutcome.DROPPED;
        });
        assertTrue(Flux.range(0, 25).flatMap(i -> send(i % 2 == 0 ? TENANT : PLATFORM,
                HttpMethod.GET, "/.env", "bad")).all(status -> status == 404).block(TIMEOUT));
        assertEquals(10, hits.size());
        assertEquals(15, meters.get("ingot.security.honeypot.hits").tag("outcome", "LIMITED").counter().count());
        clock.add(Duration.ofSeconds(1));
        assertEquals(404, send(TENANT, HttpMethod.GET, "/.env", "bad").block(TIMEOUT));
        assertEquals(11, hits.size());
        assertTrue(meters.get("ingot.security.honeypot.hits").tag("outcome", "FAILED").counter().count() > 0);
    }
}
