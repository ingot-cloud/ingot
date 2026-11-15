package com.ingot.framework.security.oauth2.server.resource.authentication;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import com.sun.net.httpserver.HttpServer;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.security.oauth2.server.authorization.RemoteSessionAuthority;
import org.junit.jupiter.api.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.web.client.RestClient;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>真实HTTP编解码契约：R、平台空租户、ISO时间和集合必须能被独立资源客户端读取。</p>
 * @author jy
 * @since 1.0.0
 */
class RemoteSessionAuthorityHttpTest {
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
