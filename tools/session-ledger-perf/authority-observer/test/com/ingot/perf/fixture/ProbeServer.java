package com.ingot.perf.fixture;

import com.ingot.framework.commons.model.bff.SessionAuthorityClientProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class ProbeServer implements AutoCloseable {
    static final String ACCESS = "/inner/session-authority/access";
    static final String BFF = "/inner/session-authority/bff-command";
    static final String ACCESS_TOKEN = "observer-test-access";
    static final String SID = "observer-test-sid";
    private static final String IDENTITY = """
            {"sid":"observer-test-sid","userId":900001,"clientId":"fixture-client",
             "username":"observer-test-account","authType":"0","userType":"0",
             "context":{"domain":"PLATFORM","accountId":"900001","memberId":"910001"},
             "authorities":[],"deptIds":[],"issuedAt":"2026-01-01T00:00:00Z","expiresAt":"2099-01-01T00:00:00Z"}
            """;

    private final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    private final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicInteger requests = new AtomicInteger();
    private volatile Reply reply = new Reply(200, false, null);

    ProbeServer() throws IOException {
        server.setExecutor(executor);
        server.createContext(ACCESS, this::handle);
        server.createContext(BFF, this::handle);
        server.start();
    }

    URI baseUri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    SessionAuthorityClientProperties properties(Duration timeout) {
        var properties = new SessionAuthorityClientProperties();
        properties.setBaseUrl(baseUri());
        properties.setClientId("observer-test-caller");
        properties.setClientSecret(Base64.getEncoder().encodeToString(new byte[32]));
        properties.setReadTimeout(timeout);
        return properties;
    }

    void reply(int status) {
        reply = new Reply(status, false, null);
    }

    void empty() {
        reply = new Reply(200, true, null);
    }

    Hold hold() {
        var hold = new Hold(new CountDownLatch(1), new CountDownLatch(1));
        reply = new Reply(200, false, hold);
        return hold;
    }

    int requests() {
        return requests.get();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
            var chosen = reply;
            requests.incrementAndGet();
            if (chosen.hold() != null) {
                chosen.hold().entered().countDown();
                if (!chosen.hold().release().await(5, TimeUnit.SECONDS)) return;
            }
            if (chosen.status() != 200) {
                exchange.sendResponseHeaders(chosen.status(), -1);
                return;
            }
            var data = chosen.empty() ? "null"
                    : exchange.getRequestURI().getPath().equals(ACCESS) ? IDENTITY : "{\"accepted\":true}";
            var response = ("{\"code\":\"S0200\",\"success\":true,\"data\":" + data + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    static void check(boolean condition, String context) {
        if (!condition) throw new AssertionError(context);
    }

    record Hold(CountDownLatch entered, CountDownLatch release) {}
    private record Reply(int status, boolean empty, Hold hold) {}
}
