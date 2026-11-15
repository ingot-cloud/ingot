package com.ingot.framework.security.oauth2.server.resource.authentication;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.sun.net.httpserver.HttpServer;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.commons.jackson.InApiTimeModule;
import com.ingot.framework.commons.model.security.*;
import com.ingot.framework.commons.utils.SessionAuthoritySignature;
import com.ingot.framework.security.oauth2.server.authorization.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>真实HTTP验证跨库时间契约与签名语义一致，禁止默认Jackson把Instant发送为数字。</p>
 * @author jy
 * @since 1.0.0
 */
class SecurityMutationTransportHttpTest {
    @Test void utcIsoRequestMatchesServiceSignatureAndRoundTripsResult() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule()).registerModule(new InApiTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        String secret = Base64.getEncoder().encodeToString(new byte[32]); var calls = new AtomicInteger(); var serverFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var request = new SecurityMutationRequest(UUID.randomUUID().toString(), 1L, UserTypeEnum.ADMIN, 0L, 0L,
                SecurityMutationType.PASSWORD_CHANGE, "a".repeat(64), Instant.parse("2030-01-01T01:02:03.123456Z"));
        server.createContext("/inner/security-mutations/", exchange -> {
            try {
                assertTrue(exchange.getRequestHeaders().getFirst("Content-Type").startsWith("application/json"));
                byte[] bytes = exchange.getRequestBody().readAllBytes(); var tree = mapper.readTree(bytes);
                assertTrue(tree.path("deadline").isTextual()); assertEquals(request.deadline().toString(), tree.path("deadline").asText());
                var decoded = mapper.readValue(bytes, SecurityMutationRequest.class); assertEquals(request, decoded);
                var headers = exchange.getRequestHeaders();
                String signature = SessionAuthoritySignature.sign(secret, "iam-mutation", headers.getFirst(SessionAuthorityConstants.SIGNED_AT_HEADER),
                        exchange.getRequestMethod(), exchange.getRequestURI().getPath(), decoded);
                assertTrue(SessionAuthoritySignature.matches(signature, headers.getFirst(SessionAuthorityConstants.SIGNATURE_HEADER)));
                calls.incrementAndGet();
                Object body = exchange.getRequestURI().getPath().equals(SecurityMutationTransport.BLOCK_PATH) ? Boolean.TRUE
                        : new SecurityMutationResult(decoded, SecurityMutationStatus.COMMITTED, 1);
                byte[] result = mapper.writeValueAsBytes(Map.of("code", "S0200", "success", true, "data", body));
                exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(200, result.length); exchange.getResponseBody().write(result);
            } catch (Throwable failure) {
                serverFailure.set(failure); exchange.sendResponseHeaders(500, -1);
            } finally { exchange.close(); }
        });
        server.start();
        try {
            var properties = new SecurityMutationPeerProperties(); properties.setBaseUrl(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
            properties.setClientId("iam-mutation"); properties.setClientSecret(secret); properties.setCallers(Map.of("auth-mutation", secret));
            assertTrue(mapper.copy().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(
                    "{\"code\":\"S0200\",\"success\":true,\"data\":true}",
                    new com.fasterxml.jackson.core.type.TypeReference<com.ingot.framework.commons.model.support.R<Boolean>>() {}).isSuccess());
            var transport = new SecurityMutationTransport(properties); transport.block(request);
            assertEquals(request, transport.result(request).request()); assertEquals(2, calls.get());
        } finally { server.stop(0); assertNull(serverFailure.get(), () -> String.valueOf(serverFailure.get())); }
    }
}
