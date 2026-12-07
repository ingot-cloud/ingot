package com.ingot.framework.security.oauth2.server.resource.authentication;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import com.sun.net.httpserver.HttpServer;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.security.oauth2.server.authorization.RemoteSessionAuthority;
import com.ingot.framework.security.oauth2.server.authorization.SessionAuthorityUnavailableException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.server.resource.BearerTokenError;
import org.springframework.web.client.RestClient;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>真实HTTP编解码与拒绝契约：有效身份可读取，401/403 与依赖503严格区分且不自动重试。</p>
 * @author jy
 * @since 1.0.0
 */
class RemoteSessionAuthorityHttpTest {
    @ParameterizedTest
    @ValueSource(ints = {401, 403, 503})
    void failureStatusNeverProducesAnIdentityOrAnAutomaticRetry(int status) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/inner/session-authority/access", exchange -> {
            calls.incrementAndGet(); exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(status, -1); exchange.close();
        });
        server.start();
        try {
            var properties = new SessionAuthorityClientProperties();
            properties.setBaseUrl(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
            properties.setClientId("fixture");
            properties.setClientSecret(Base64.getEncoder().encodeToString(new byte[32]));
            var authority = new RemoteSessionAuthority(properties);
            if (status == 503) {
                var failure = assertThrows(SessionAuthorityUnavailableException.class,
                        () -> authority.resolveAccessToken("fixture-access", "fixture-sid"));
                assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ((BearerTokenError) failure.getError()).getHttpStatus());
            } else {
                assertTrue(authority.resolveAccessToken("fixture-access", "fixture-sid").isEmpty());
            }
            assertEquals(1, calls.get());
        } finally { server.stop(0); }
    }

    @Test void actualWireEnvelopeDeserializesWithoutApplicationObjectMapper() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String response = """
                {"code":"S0200","message":"Success","data":{"sid":"fixture-sid","userId":900001,
                "clientId":"client","username":"account","authType":"0","userType":"0",
                "context":{"domain":"PLATFORM","accountId":"900001","memberId":"910001"},
                "authorities":[],"deptIds":[],"issuedAt":"2026-11-13T08:00:00Z","expiresAt":"2099-11-13T09:00:00Z"},"success":true}
                """;
        server.createContext("/inner/session-authority/access", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var direct = RestClient.builder().baseUrl(base.toString()).build().post().uri("/inner/session-authority/access")
                    .body(new AuthorityAccessProof("fixture-access", "fixture-sid")).retrieve().body(new ParameterizedTypeReference<R<AuthorityIdentity>>() {});
            assertNotNull(direct); assertTrue(direct.isSuccess()); assertEquals(900001L, direct.getData().userId());
            var properties = new SessionAuthorityClientProperties(); properties.setBaseUrl(base); properties.setClientId("fixture");
            properties.setClientSecret(Base64.getEncoder().encodeToString(new byte[32]));
            var online = new RemoteSessionAuthority(properties).resolveAccessToken("fixture-access", "fixture-sid").orElseThrow();
            assertNull(online.getTenantId()); assertEquals(900001L, online.getUserId());
        } finally { server.stop(0); }
    }
}
