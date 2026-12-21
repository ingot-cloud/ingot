package com.ingot.framework.file;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.file.api.FileProtocol.Actor;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证真实 HTTP 委托的组织上下文与在线身份相符，且不跨请求复用。</p>
 * @author jy
 * @since 1.0.0
 */
class RemoteFileSourceTest {

    @Test
    void delegatedTenantFollowsAuthenticatedActorOnly() throws Exception {
        var received = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/inner/file/v1/access/batch", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                received.add(exchange.getRequestHeaders().getFirst("Tenant"));
                byte[] body = (received.size() > 3 ? """
                        {"code":"S0200","data":{"items":[{"refId":"r","decision":"ALLOW"}]}}
                        """ : """
                        {"code":"S0200","data":{"items":[]}}
                        """).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        var signer = new FileClient("file", "iam", new byte[32], Clock.systemUTC());
        var tenant = new Actor("TENANT", "43", "1", "2", "USER", "tenant");
        var platform = new Actor("PLATFORM", null, "1", "3", "USER", "platform");
        var app = new Actor("APP", "44", "4", "4", "APP", "mobile");
        var current = new java.util.concurrent.atomic.AtomicReference<>(tenant);
        try (var source = new RemoteFileSource("iam", origin, signer,
                () -> new RemoteFileSource.Identity(current.get(), "Bearer fixture"), new ObjectMapper())) {
            assertThrows(SecurityException.class, () -> source.access(platform, "THUMBNAIL", "SMALL", List.of(), 1500));
            for (var actor : List.of(tenant, platform, app)) {
                current.set(actor);
                source.access(actor, "THUMBNAIL", "SMALL", List.of(), 1500);
            }
            assertEquals(java.util.Arrays.asList("43", null, "44"), received);
            assertThrows(IllegalStateException.class,
                    () -> source.access(app, "THUMBNAIL", "SMALL", List.of(), 1500));
        }
        finally {
            server.stop(0);
        }
    }

    @Test
    void onlyExplicitBusinessDenialAfterSuccessfulServiceAuthenticationIsForbidden() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var responses = new java.util.ArrayDeque<>(List.of(401, 403, 503, 200, 200));
        server.createContext("/inner/file/v1/access/batch", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                int status = responses.remove();
                byte[] bytes = (responses.size() == 1
                        ? "{\"code\":\"ActionDenied\",\"success\":false,\"data\":{}}"
                        : "{\"code\":\"ActionDenied\",\"success\":false}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var actor = new Actor("TENANT", "43", "1", "2", "USER", "tenant");
        try (var source = new RemoteFileSource("iam", URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                new FileClient("file", "iam", new byte[32], Clock.systemUTC()),
                () -> new RemoteFileSource.Identity(actor, "Bearer fixture"), new ObjectMapper())) {
            for (int i=0;i<4;i++) assertThrows(IllegalStateException.class,
                    () -> source.access(actor,"THUMBNAIL","SMALL",List.of(),1500));
            assertEquals(403, assertThrows(RemoteFileSource.Rejected.class,
                    () -> source.access(actor,"THUMBNAIL","SMALL",List.of(),1500)).status());
        } finally {
            server.stop(0);
        }
    }
}
