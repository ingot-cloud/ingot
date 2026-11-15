package com.ingot.framework.feign;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.stream.Collectors;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ingot.framework.feign.codec.InErrorDecoder;
import com.ingot.framework.feign.exception.InFeignException;
import com.ingot.framework.feign.reactive.FeignReactiveContextHolder;
import com.ingot.framework.feign.reactive.ReactiveOAuth2FeignRequestInterceptor;
import feign.Request;
import feign.RequestTemplate;
import feign.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * <p>转发内容与错误语义保持不变，Servlet/WebFlux认证头及下游错误载荷不得进入日志。</p>
 * @author jy
 * @since 1.0.0
 */
class FeignCredentialLoggingTest {
    @AfterEach void clear() { RequestContextHolder.resetRequestAttributes(); FeignReactiveContextHolder.clear(); }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer private-access-credential", "Basic ZHVtbXk6cHJpdmF0ZS1zZWNyZXQ="})
    void servletRelaysCredentialWithoutLoggingItsValue(String credential) {
        var request = new MockHttpServletRequest(); request.addHeader(HttpHeaders.AUTHORIZATION, credential);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request)); var template = new RequestTemplate();
        String logs = capture(OAuth2FeignRequestInterceptor.class, () -> new OAuth2FeignRequestInterceptor().apply(template));
        assertThat(template.headers().get(HttpHeaders.AUTHORIZATION)).containsExactly(credential);
        assertThat(logs).doesNotContain(credential);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer private-access-credential", "Basic ZHVtbXk6cHJpdmF0ZS1zZWNyZXQ="})
    void reactiveRelayNeverLogsCredentialValue(String credential) {
        FeignReactiveContextHolder.setExchange(MockServerWebExchange.from(MockServerHttpRequest.get("/fixture").header(HttpHeaders.AUTHORIZATION, credential).build()));
        var template = new RequestTemplate();
        String logs = capture(ReactiveOAuth2FeignRequestInterceptor.class, () -> new ReactiveOAuth2FeignRequestInterceptor().apply(template));
        assertThat(template.headers().get(HttpHeaders.AUTHORIZATION)).containsExactly(credential);
        assertThat(logs).doesNotContain(credential);
    }

    @Test
    void downstreamErrorBodyDoesNotLeakCredentialsOrSessionIdentifiers() {
        String body = "{\"code\":\"BFF_AUTH_UNAVAILABLE\",\"message\":\"unavailable\",\"data\":{\"accessToken\":\"private-error-token\",\"sid\":\"private-error-session\"}}";
        var request = Request.create(Request.HttpMethod.POST, "https://auth.example.test/inner/fixture", Map.of(), new byte[0], StandardCharsets.UTF_8, new RequestTemplate());
        var response = Response.builder().request(request).status(503).reason("unavailable").headers(Map.of()).body(body, StandardCharsets.UTF_8).build();
        String logs = capture(InErrorDecoder.class, () -> {
            var failure = (InFeignException) new InErrorDecoder().decode("fixture", response);
            assertThat(failure.getCode()).isEqualTo("BFF_AUTH_UNAVAILABLE");
        });
        assertThat(logs).doesNotContain("private-error-token", "private-error-session");
    }

    private String capture(Class<?> type, Runnable operation) {
        Logger logger = (Logger) LoggerFactory.getLogger(type); Level previous = logger.getLevel();
        var appender = new ListAppender<ILoggingEvent>(); appender.start(); logger.addAppender(appender); logger.setLevel(Level.DEBUG);
        try { operation.run(); return appender.list.stream().map(ILoggingEvent::getFormattedMessage).collect(Collectors.joining("\n")); }
        finally { logger.detachAppender(appender); logger.setLevel(previous); appender.stop(); }
    }
}
