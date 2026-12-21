package com.ingot.framework.file;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import javax.net.ssl.SSLContext;

import com.ingot.framework.commons.constants.*;
import com.ingot.framework.commons.model.bff.FileWork;
import com.ingot.framework.feign.FeignHeaderRelay;
import com.ingot.framework.security.file.FileIsolation;
import com.ingot.framework.security.file.FileReceiver;
import feign.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 只改变已准入文件请求的 IAM 传输，保留原 Feign 编解码、实际 AT 和内部身份。 */
public final class FileIamChannel implements Capability, AutoCloseable {
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "ingot.file-isolation.enabled", havingValue = "true")
    public static class Registration {
        @Bean
        FileIamChannel fileIamChannel(FileIsolation.Transport transport,
                @Value("${ingot.file-isolation.iam-origin:${ingot.file.business.iam.origin:}}") URI origin) {
            return new FileIamChannel(origin, transport.ssl());
        }
    }

    private final URI origin;
    private final HttpClient client;

    FileIamChannel(URI origin, SSLContext tls) {
        if (origin == null || !"https".equals(origin.getScheme()) || origin.getHost() == null
                || !origin.getRawPath().isEmpty() || origin.getRawUserInfo() != null
                || origin.getRawQuery() != null || origin.getRawFragment() != null)
            throw new IllegalArgumentException("Invalid dedicated IAM origin");
        this.origin = origin;
        client = HttpClient.newBuilder().sslContext(tls).connectTimeout(Duration.ofMillis(500))
                .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1).build();
    }

    @Override public Client enrich(Client business) {
        return (request, options) -> {
            if (!FileWork.active()) return business.execute(request, options);
            var uri = URI.create(request.url());
            var template = request.requestTemplate();
            var target = template == null ? null : template.feignTarget();
            if (!ServiceNameConstants.IAM_SERVICE.equals(uri.getHost())
                    && (target == null || !ServiceNameConstants.IAM_SERVICE.equals(target.name())))
                return business.execute(request, options);
            String path = uri.getRawPath();
            if (!FileReceiver.IAM_READS.contains(path) || request.httpMethod() != Request.HttpMethod.POST
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || request.body() == null || request.body().length == 0 || request.body().length > 65536)
                throw new IOException("Invalid file IAM request");
            var call = HttpRequest.newBuilder(origin.resolve(path)).header("Content-Type", "application/json")
                    .header(SecurityConstants.HEADER_FROM, SecurityConstants.HEADER_FROM_INSIDE_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(request.body()));
            request.headers().forEach((key, values) -> {
                if (FeignHeaderRelay.shouldRelay(key) || HeaderConstants.TENANT.equalsIgnoreCase(key))
                    values.forEach(value -> call.header(key, value));
            });
            try {
                var reply = FileWork.send(client, call, 1500);
                if (reply.statusCode() == 429 && reply.headers().firstValue("X-FC-Error")
                        .filter("FileThrottled"::equals).isPresent()) {
                    FileWork.markThrottled();
                    // 不把 Retry-After 交给 Feign 自动重试。
                    throw new IllegalStateException("File IAM admission refused");
                }
                return Response.builder().request(request).status(reply.statusCode())
                        .headers(new java.util.HashMap<>(reply.headers().map())).body(reply.body()).build();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("File IAM request interrupted", interrupted);
            }
        };
    }

    @Override public void close() { client.close(); }
}
