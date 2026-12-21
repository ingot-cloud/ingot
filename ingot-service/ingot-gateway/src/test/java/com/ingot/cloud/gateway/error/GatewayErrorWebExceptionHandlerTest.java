package com.ingot.cloud.gateway.error;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.commons.constants.BffConstants;
import com.ingot.framework.commons.constants.ServiceNameConstants;
import com.ingot.framework.commons.model.bff.BffErrorCode;
import com.ingot.framework.commons.model.status.BaseErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpStatus;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ResponseStatusException;

import java.net.ConnectException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证网关异常不会把上游实现细节传给管理端。</p>
 * @author jy
 * @since 1.0.0
 */
class GatewayErrorWebExceptionHandlerTest {
    private final ObjectMapper json = new ObjectMapper();
    private final GatewayErrorWebExceptionHandler handler = new GatewayErrorWebExceptionHandler(json);

    @Test
    void iamConnectionFailureUsesMatchedRouteAndKeepsSession() throws Exception {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/v1/tenant/members").build());
        var route = Route.async().id("iam").uri("lb://" + ServiceNameConstants.IAM_SERVICE)
                .predicate(request -> true).build();
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR, route);
        handler.handle(exchange, new ConnectException("fixture-diagnostic")).block();
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exchange.getResponse().getStatusCode());
        var body = json.readTree(exchange.getResponse().getBodyAsString().block());
        assertEquals(BaseErrorCode.REQUEST_FALLBACK.getCode(), body.path("code").asText());
        assertFalse(body.toString().contains("fixture-diagnostic"));
        assertFalse(exchange.getResponse().getHeaders().containsKey("Set-Cookie"));
        assertSafe(new ConnectException("fixture-diagnostic"), HttpStatus.INTERNAL_SERVER_ERROR,
                BaseErrorCode.INTERNAL_SERVER_ERROR);
    }

    @Test
    void unexpectedGatewayFailureReturnsSafeHttp500() throws Exception {
        assertSafe(new IllegalStateException("fixture-diagnostic"), HttpStatus.INTERNAL_SERVER_ERROR,
                BaseErrorCode.INTERNAL_SERVER_ERROR);
    }

    @Test
    void responseStatusPreservesAccessDenialWithoutDiagnosticReason() throws Exception {
        assertSafe(new ResponseStatusException(HttpStatus.FORBIDDEN, "fixture-diagnostic"),
                HttpStatus.FORBIDDEN, BaseErrorCode.FORBIDDEN);
    }

    @Test
    void bffStorageFailureReturns503WithoutCredentialsOrImplementationDetails() throws Exception {
        for (String path : new String[]{BffConstants.ORGANIZATIONS_QUERY, BffConstants.SWITCH_TRANSACTIONS,
                BffConstants.SWITCH_TRANSACTIONS + "/fixture/commit", BffConstants.ME}) {
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.post(path).build());
            handler.handle(exchange, new QueryTimeoutException("fixture-diagnostic")).block();
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exchange.getResponse().getStatusCode());
            var body = json.readTree(exchange.getResponse().getBodyAsString().block());
            assertEquals(BffErrorCode.AUTH_UNAVAILABLE.getCode(), body.path("code").asText());
            assertEquals(BffErrorCode.AUTH_UNAVAILABLE.getText(), body.path("message").asText());
            assertFalse(body.toString().contains("fixture-diagnostic"));
            assertFalse(exchange.getResponse().getHeaders().containsKey("Set-Cookie"));
        }
    }

    @Test
    void storageMappingIsLimitedToBffPathsAndDoesNotMaskProgrammingFailures() {
        for (String path : new String[]{"/fixture", BffConstants.ROOT + "-other"}) {
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.get(path).build());
            handler.handle(exchange, new QueryTimeoutException("fixture-diagnostic")).block();
            assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, exchange.getResponse().getStatusCode());
        }
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get(BffConstants.ME).build());
        handler.handle(exchange, new IllegalStateException("fixture-diagnostic")).block();
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, exchange.getResponse().getStatusCode());
    }

    private void assertSafe(Throwable failure, HttpStatus status, BaseErrorCode code) throws Exception {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/fixture").build());
        handler.handle(exchange, failure).block();
        assertEquals(status, exchange.getResponse().getStatusCode());
        var body = json.readTree(exchange.getResponse().getBodyAsString().block());
        assertEquals(code.getCode(), body.path("code").asText());
        assertEquals(code.getText(), body.path("message").asText());
        assertFalse(body.toString().contains("fixture-diagnostic"));
    }
}
