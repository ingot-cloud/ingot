package com.ingot.cloud.gateway.filter;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.commons.constants.*;
import com.ingot.framework.commons.model.bff.BffSession;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * <p>
 * 双端口只消费当前应用Cookie，拒绝无效sid/域，并清匿名端点Bearer。
 * </p>
 *
 * @author jy
 * @since 1.0.0
 */
class SessionTokenRelayFilterCookieTest {

    private static final String ID = "abcdefghijklmnopqrstuv1234";

    @Test
    void publicKeyReadAfterLogoutDoesNotUseSessionOrBearer() {
        var authority = mock(com.ingot.cloud.gateway.filter.auth.internal.ReactiveSessionAuthority.class);
        var filter = new SessionTokenRelayFilter(authority, new ObjectMapper(), BffAppContextFilterTest.properties());
        for (boolean hasBearer : List.of(false, true)) {
            var request = MockServerHttpRequest.get(SecurityConstants.HYBRID_PUBLIC_KEYS_PATH)
                .header(HttpHeaders.HOST, "127.0.0.1:8443")
                .cookie(new HttpCookie("__Host-IN_PLATFORM_SESSION", ID));
            if (hasBearer) {
                request.header(HttpHeaders.AUTHORIZATION, "Bearer previous");
            }
            var exchange = MockServerWebExchange.from(request);
            var forwarded = new AtomicReference<org.springframework.http.server.reactive.ServerHttpRequest>();
            filter.filter(exchange, next -> {
                forwarded.set(next.getRequest());
                return Mono.empty();
            }).block();
            assertNotNull(forwarded.get());
            assertNull(forwarded.get().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
        }
        verifyNoInteractions(authority);
    }

    @Test
    void otherRequestsStillCheckSessionAuthority() {
        var authority = mock(com.ingot.cloud.gateway.filter.auth.internal.ReactiveSessionAuthority.class);
        when(authority.bff(any())).thenReturn(Mono.empty());
        var filter = new SessionTokenRelayFilter(authority, new ObjectMapper(), BffAppContextFilterTest.properties());
        for (var request : List.of(MockServerHttpRequest.post(SecurityConstants.HYBRID_PUBLIC_KEYS_PATH),
                MockServerHttpRequest.get(SecurityConstants.HYBRID_PUBLIC_KEYS_PATH + "/details"))) {
            var exchange = MockServerWebExchange.from(request.header(HttpHeaders.HOST, "127.0.0.1:8443")
                .header(HttpHeaders.ORIGIN, "https://127.0.0.1:8443")
                .cookie(new HttpCookie("__Host-IN_PLATFORM_SESSION", ID)));
            filter.filter(exchange, ignored -> Mono.error(new AssertionError("revoked session forwarded"))).block();
            assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
        }
        verify(authority, times(2)).bff(any());
    }

    @Test
    void ignoresOtherApplicationAndLegacyCookies() {
        var redis = mock(com.ingot.cloud.gateway.filter.auth.internal.ReactiveSessionAuthority.class);
        var x = MockServerWebExchange.from(MockServerHttpRequest.get("/iam/me")
            .header("Host", "127.0.0.1:8443")
            .cookie(new HttpCookie("__Host-IN_TENANT_SESSION", ID), new HttpCookie("__Host-IN_SESSION", ID)));
        new SessionTokenRelayFilter(redis, new ObjectMapper(), BffAppContextFilterTest.properties()).filter(x, e -> {
            assertNull(e.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            return Mono.empty();
        }).block();
        verifyNoInteractions(redis);
    }

    @Test
    void stripsBearerForAnonymousLoginAndMe() {
        for (String path : List.of(BffConstants.CSRF, BffConstants.PLATFORM_LOGIN, BffConstants.TENANT_SELECT,
                BffConstants.ME, BffConstants.ORGANIZATIONS_QUERY, BffConstants.SWITCH_TRANSACTIONS,
                BffConstants.SWITCH_TRANSACTIONS + "/" + ID + "/commit",
                BffConstants.PLATFORM_TRANSACTIONS + "/" + ID + "/resume")) {
            var redis = mock(com.ingot.cloud.gateway.filter.auth.internal.ReactiveSessionAuthority.class);
            var x = MockServerWebExchange
                .from(MockServerHttpRequest.post(path).header(HttpHeaders.AUTHORIZATION, "Bearer attacker"));
            new SessionTokenRelayFilter(redis, new ObjectMapper(), BffAppContextFilterTest.properties())
                .filter(x, e -> {
                    assertNull(e.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
                    return Mono.empty();
                })
                .block();
            verifyNoInteractions(redis);
        }
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    @Test void staleTenantPageCannotWriteUsingNewOrganizationCookie() throws Exception {
        var mapper = new ObjectMapper();
        var redis = mock(com.ingot.cloud.gateway.filter.auth.internal.ReactiveSessionAuthority.class);
        var session = new BffSession();
        session.setAppId("tenant-admin"); session.setSessionId(ID); session.setBindingId(ID);
        session.setTransactionId("new-context-version"); session.setDomain("TENANT");
        session.setClientId("tenant-admin-client"); session.setTenantId("43");
        session.setSid("new-sid"); session.setAccessToken("new-token");
        var accepted = new com.ingot.framework.commons.model.bff.BffLedgerResult(); accepted.setSession(session);
        when(redis.bff(any())).thenReturn(Mono.just(accepted));
        var filter = new SessionTokenRelayFilter(redis, mapper, BffAppContextFilterTest.properties());
        for (String version : List.of("", "old-context-version", "new-context-version")) {
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/iam/v1/tenant/mutation")
                    .header("Host", "127.0.0.1:9443").header("Origin", "https://127.0.0.1:9443")
                    .header(HeaderConstants.BFF_CONTEXT_VERSION, version).cookie(new HttpCookie("__Host-IN_TENANT_SESSION", ID)));
            var forwarded = new java.util.concurrent.atomic.AtomicBoolean();
            filter.filter(exchange, e -> { forwarded.set(true); return Mono.empty(); }).block();
            assertEquals(version.equals("new-context-version"), forwarded.get());
            if (!forwarded.get()) {
                assertEquals(HttpStatus.CONFLICT, exchange.getResponse().getStatusCode());
                assertTrue(exchange.getResponse().getBodyAsString().block().contains("BFF_CONTEXT_CHANGED"));
            }
        }
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    @Test
    void relayConfirmsDeliveryAndOnlyUsesPlatformKey() throws Exception {
        var mapper = new ObjectMapper();
        var redis = mock(com.ingot.cloud.gateway.filter.auth.internal.ReactiveSessionAuthority.class);
        var session = new BffSession();
        session.setAppId("platform-admin");
        session.setSessionId(ID);
        session.setBindingId(ID);
        session.setDomain("PLATFORM");
        session.setClientId("platform-admin-client");
        session.setSid("internal-sid");
        session.setAccessToken("server-token");
        session.setUserId(9L);
        var accepted = new com.ingot.framework.commons.model.bff.BffLedgerResult(); accepted.setSession(session);
        var identity = new com.ingot.framework.commons.model.bff.AuthorityIdentity("internal-sid", 9L, null,
                session.getClientId(), "test", "0", "0", null, null, null,
                java.time.Instant.now(), java.time.Instant.now().plusSeconds(60));
        accepted.setRelayIdentity(identity);
        when(redis.bff(any())).thenAnswer(call -> {
            com.ingot.framework.commons.model.bff.BffLedgerCommand command = call.getArgument(0);
            assertEquals("platform-admin", command.getAppId()); assertEquals(ID, command.getId()); assertTrue(command.isConfirmDelivery());
            return Mono.just(accepted);
        });
        var x = MockServerWebExchange.from(MockServerHttpRequest.get("/iam/me")
            .header("Host", "127.0.0.1:8443")
            .cookie(new HttpCookie("__Host-IN_PLATFORM_SESSION", ID), new HttpCookie("__Host-IN_TENANT_SESSION", ID)));
        var f = new SessionTokenRelayFilter(redis, mapper, BffAppContextFilterTest.properties());
        f.filter(x, e -> {
            assertEquals("Bearer server-token", e.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            assertSame(identity, SessionTokenRelayFilter.consume(e, "server-token", "internal-sid"));
            assertNull(SessionTokenRelayFilter.consume(e, "server-token", "internal-sid"));
            return Mono.empty();
        }).block();
        f.filter(x, e -> {
            assertNull(SessionTokenRelayFilter.consume(e, "other-token", "internal-sid"));
            assertNull(SessionTokenRelayFilter.consume(e, "server-token", "internal-sid"));
            return Mono.empty();
        }).block();
        session.setUserId(10L);
        f.filter(x, e -> Mono.error(new AssertionError("mismatched account"))).block();
        assertEquals(HttpStatus.UNAUTHORIZED, x.getResponse().getStatusCode());
        doReturn(Mono.just(new com.ingot.framework.commons.model.bff.BffLedgerResult())).when(redis).bff(any());
        var invalid = MockServerWebExchange.from(MockServerHttpRequest.get("/iam/me")
            .header("Host", "127.0.0.1:8443")
            .cookie(new HttpCookie("__Host-IN_PLATFORM_SESSION", ID)));
        f.filter(invalid, e -> {
            fail("revoked sid routed");
            return Mono.empty();
        }).block();
        assertEquals(HttpStatus.UNAUTHORIZED, invalid.getResponse().getStatusCode());
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    @Test
    void unavailableAuthorityIs503AndDoesNotClearCookies() {
        var redis = mock(com.ingot.cloud.gateway.filter.auth.internal.ReactiveSessionAuthority.class);
        when(redis.bff(any())).thenReturn(Mono.error(new org.springframework.web.server.ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)));
        var x = MockServerWebExchange.from(MockServerHttpRequest.get("/iam/me")
            .header("Host", "127.0.0.1:8443")
            .cookie(new HttpCookie("__Host-IN_PLATFORM_SESSION", ID)));
        new SessionTokenRelayFilter(redis, new ObjectMapper(), BffAppContextFilterTest.properties()).filter(x, e -> {
            fail("unavailable authority routed");
            return Mono.empty();
        }).block();
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, x.getResponse().getStatusCode());
        assertTrue(x.getResponse().getCookies().isEmpty());
    }

    @Test
    void crossOriginCookieWritesFailBeforeReadingAuthorityButExplicitBearerIsUnchanged() {
        var redis = mock(com.ingot.cloud.gateway.filter.auth.internal.ReactiveSessionAuthority.class);
        var filter = new SessionTokenRelayFilter(redis, new ObjectMapper(), BffAppContextFilterTest.properties());
        for (String origin : List.of("null", "https://127.0.0.1:9443", "https://evil.example")) {
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/iam/v1/mutation")
                .header("Host", "127.0.0.1:8443")
                .header("Origin", origin)
                .cookie(new HttpCookie("__Host-IN_PLATFORM_SESSION", ID)));
            filter.filter(exchange, e -> {
                fail("cross origin Cookie write routed");
                return Mono.empty();
            }).block();
            assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
        }
        var explicit = MockServerWebExchange.from(MockServerHttpRequest.post("/oauth/client")
            .header("Host", "127.0.0.1:8443")
            .header("Authorization", "Basic explicit-client")
            .cookie(new HttpCookie("__Host-IN_PLATFORM_SESSION", ID)));
        filter.filter(explicit, e -> {
            assertEquals("Basic explicit-client", e.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            return Mono.empty();
        }).block();
        verifyNoInteractions(redis);
    }

}
