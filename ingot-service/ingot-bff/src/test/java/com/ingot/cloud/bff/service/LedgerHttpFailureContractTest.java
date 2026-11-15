package com.ingot.cloud.bff.service;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import com.ingot.framework.commons.model.bff.BffErrorCode;
import com.ingot.cloud.auth.api.config.BffAuthorityErrorDecoder;
import com.ingot.framework.feign.exception.InFeignException;
import com.sun.net.httpserver.HttpServer;
import feign.Client;
import feign.Feign;
import feign.Headers;
import feign.RequestLine;
import feign.Request;
import feign.RequestTemplate;
import feign.Response;
import feign.Retryer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>通过真实HTTP验证权威拒绝码的Feign传递，禁止认证失败被误作依赖故障或自动重放。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerHttpFailureContractTest {
    @Test
    void absentDependencyErrorBodyRemainsUnavailable() {
        var response = errorResponse().build();
        var failure = (InFeignException) new BffAuthorityErrorDecoder().decode("fixture", response);
        assertEquals(BffErrorCode.AUTH_UNAVAILABLE.getCode(), failure.getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"private-invalid-error-content", "{\"code\":42}"})
    void malformedAuthorityBodyNeverEscapesAsCredentialBearingTransportError(String body) {
        var response = errorResponse().body(body, StandardCharsets.UTF_8).build();
        var failure = (InFeignException) new BffAuthorityErrorDecoder().decode("fixture", response);
        assertEquals(BffErrorCode.AUTH_UNAVAILABLE.getCode(), failure.getCode());
        assertEquals(BffErrorCode.AUTH_UNAVAILABLE.getText(), failure.getMessage());
    }

    @ParameterizedTest
    @EnumSource(value = BffErrorCode.class, names = {"TOKEN_INVALID", "CONTEXT_CHANGED", "AUTH_UNAVAILABLE"})
    void authorityErrorSurvivesHttpTransportWithoutReplay(BffErrorCode error) throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/command", exchange -> {
            requests.incrementAndGet(); exchange.getRequestBody().readAllBytes();
            byte[] body = ("{\"code\":\"" + error.getCode() + "\",\"message\":\"fixture\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(error.getHttpStatus(), body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            var client = Feign.builder().client(new Client.Default(null, null)).retryer(Retryer.NEVER_RETRY)
                    .errorDecoder(new BffAuthorityErrorDecoder()).target(Command.class, "http://127.0.0.1:" + server.getAddress().getPort());
            var failure = assertThrows(InFeignException.class, () -> client.execute("{}"));
            assertEquals(error.getCode(), failure.getCode()); assertEquals(1, requests.get());
        } finally { server.stop(0); }
    }

    private Response.Builder errorResponse() {
        var request = Request.create(Request.HttpMethod.POST, "http://127.0.0.1/command", Map.of(),
                new byte[0], StandardCharsets.UTF_8, new RequestTemplate());
        return Response.builder().request(request).status(BffErrorCode.AUTH_UNAVAILABLE.getHttpStatus()).headers(Map.of());
    }

    /**
     * <p>只用于真实HTTP传输测试的无凭据命令。</p>
     * @author jy
     * @since 1.0.0
     */
    interface Command {
        /** 一次发送固定JSON，不在客户端重试。 */
        @RequestLine("POST /command")
        @Headers("Content-Type: application/json")
        String execute(String body);
    }
}
