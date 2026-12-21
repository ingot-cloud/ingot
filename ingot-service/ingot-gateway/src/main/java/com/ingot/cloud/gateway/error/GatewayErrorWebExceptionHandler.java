package com.ingot.cloud.gateway.error;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.commons.constants.BffConstants;
import com.ingot.framework.commons.constants.ServiceNameConstants;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.BffErrorCode;
import com.ingot.framework.commons.model.status.BaseErrorCode;
import com.ingot.framework.commons.model.support.R;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.web.reactive.error.ErrorWebExceptionHandler;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.ConnectException;

/**
 * <p>映射网关协议异常，保持 BFF 存储故障的 503 语义并隐藏底层诊断。</p>
 *
 * @author wangchao
 * @since 1.0.0
 */
@Slf4j
@Order(-1)
@Component
@RequiredArgsConstructor
public class GatewayErrorWebExceptionHandler implements ErrorWebExceptionHandler {
    private final ObjectMapper objectMapper;

    /** BFF 存储故障和 IAM 上游连接失败返回 503，其他异常沿用已知状态及安全通用提示。 */
    @NonNull
    @Override
    public Mono<Void> handle(ServerWebExchange exchange, @NonNull Throwable ex) {
        ServerHttpResponse response = exchange.getResponse();
        log.debug("[GatewayErrorWebExceptionHandler] - error", ex);

        if (response.isCommitted()) {
            return Mono.error(ex);
        }

        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        R<?> r;
        String path = exchange.getRequest().getURI().getPath();
        if (ex instanceof DataAccessException
                && (BffConstants.ROOT.equals(path) || path.startsWith(BffConstants.ROOT + "/"))) {
            response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
            r = R.error(BffErrorCode.AUTH_UNAVAILABLE);
        } else if (ex instanceof ConnectException && isIamRoute(exchange)) {
            response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
            r = R.error(BaseErrorCode.REQUEST_FALLBACK);
        } else if (ex instanceof BizException business
                && !BaseErrorCode.INTERNAL_SERVER_ERROR.getCode().equals(business.getCode())) {
            r = R.error(business.getCode(), business.getMessage());
        } else if (ex instanceof ResponseStatusException status) {
            HttpStatusCode statusCode = status.getStatusCode();
            response.setStatusCode(statusCode);
            r = R.error(switch (statusCode.value()) {
                case 400 -> BaseErrorCode.BAD_REQUEST;
                case 401 -> BaseErrorCode.UNAUTHORIZED;
                case 403 -> BaseErrorCode.FORBIDDEN;
                case 404 -> BaseErrorCode.NOT_FOUND;
                case 405 -> BaseErrorCode.METHOD_NOT_ALLOWED;
                case 503 -> BaseErrorCode.REQUEST_FALLBACK;
                default -> BaseErrorCode.INTERNAL_SERVER_ERROR;
            });
        } else {
            log.error("网关处理请求失败", ex);
            response.setStatusCode(HttpStatus.INTERNAL_SERVER_ERROR);
            r = R.error500();
        }

        R<?> finalResponse = r;
        return response.writeWith(Mono.fromSupplier(() -> {
            DataBufferFactory bufferFactory = response.bufferFactory();
            try {
                return bufferFactory.wrap(objectMapper.writeValueAsBytes(finalResponse));
            } catch (JsonProcessingException e) {
                log.error("GatewayErrorWebExceptionHandler - Error writing response", ex);
                return bufferFactory.wrap(new byte[0]);
            }
        }));
    }

    private static boolean isIamRoute(ServerWebExchange exchange) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        return route != null && ServiceNameConstants.IAM_SERVICE.equals(route.getUri().getHost());
    }
}
