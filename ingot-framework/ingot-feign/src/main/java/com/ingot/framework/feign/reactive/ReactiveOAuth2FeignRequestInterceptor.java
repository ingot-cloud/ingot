package com.ingot.framework.feign.reactive;

import com.ingot.framework.feign.FeignHeaderRelay;
import feign.RequestInterceptor;
import feign.RequestTemplate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.web.server.ServerWebExchange;

/**
 * <p>WebFlux / Gateway 环境的 Feign 请求拦截器。</p>
 *
 * <p>语义与 {@link com.ingot.framework.feign.OAuth2FeignRequestInterceptor} 对齐：
 * 转发 {@link com.ingot.framework.feign.FeignHeaderRelay} 清单中的身份头并标记内部调用；
 * 不依赖 {@code jakarta.servlet.http.HttpServletRequest}。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Slf4j
public class ReactiveOAuth2FeignRequestInterceptor implements RequestInterceptor {

    /** 按既有白名单转发身份头，日志只记录字段名，不记录凭据或设备值。 */
    @Override
    public void apply(RequestTemplate template) {
        log.debug(">>> ReactiveOAuth2FeignRequestInterceptor - start.");

        relayHeader(template);
        FeignHeaderRelay.applyInsideHeader(template);

        log.debug(">>> ReactiveOAuth2FeignRequestInterceptor - end.");
    }

    private void relayHeader(RequestTemplate template) {
        ServerWebExchange exchange = FeignReactiveContextHolder.getExchange().orElse(null);
        if (exchange == null) {
            return;
        }

        HttpHeaders headers = exchange.getRequest().getHeaders();
        headers.forEach((headerName, headerValues) -> {
            if (!FeignHeaderRelay.shouldRelay(headerName) || headerValues == null || headerValues.isEmpty()) {
                return;
            }
            log.debug(">>> ReactiveOAuth2FeignRequestInterceptor - relay header >> set key={}", headerName);
            template.header(headerName, headerValues);
        });
    }
}
