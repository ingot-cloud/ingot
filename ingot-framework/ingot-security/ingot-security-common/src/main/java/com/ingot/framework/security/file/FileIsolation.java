package com.ingot.framework.security.file;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import javax.net.ssl.SSLContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.commons.constants.*;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.security.oauth2.server.authorization.SessionAuthorityUnavailableException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.*;
import org.springframework.context.annotation.*;

/** 先配置接收者的独立监听和证书，再显式切换发送者。严禁专池失败后重发到业务端口。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ingot.file-isolation.enabled", havingValue = "true")
@EnableConfigurationProperties(FileChannels.class)
public class FileIsolation {
    @Bean(destroyMethod = "close")
    public Transport fileTransport(FileChannels channels, ObjectMapper mapper) throws Exception {
        return new Transport(URI.create(channels.authOrigin()), channels.client(), mapper);
    }

    /** 同步读取实际 AT。传输截止包含整个响应体。 */
    public static final class Transport implements AutoCloseable {
        private final URI endpoint;
        private final HttpClient client;
        private final ObjectMapper mapper;
        private final SSLContext ssl;

        Transport(URI origin, SSLContext ssl, ObjectMapper mapper) {
            if (!"https".equals(origin.getScheme()) || origin.getHost() == null || !origin.getPath().isEmpty()
                    || origin.getUserInfo() != null || origin.getRawQuery() != null || origin.getRawFragment() != null)
                throw new IllegalArgumentException("Invalid dedicated file authority");
            this.ssl = ssl;
            this.mapper = mapper;
            this.endpoint = origin.resolve(SessionAuthorityConstants.RESOLVE_ACCESS);
            client = HttpClient.newBuilder().sslContext(ssl).connectTimeout(Duration.ofMillis(500))
                    .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1).build();
        }

        public SSLContext ssl() { return ssl; }

        /** 在传输层校验响应，避免携带 AT、签名的调用匹配通用 R 请求日志切面。 */
        public AuthorityIdentity resolve(AuthorityAccessProof proof, String caller, String at, String signature) {
            try {
                var request = HttpRequest.newBuilder(endpoint)
                        .header("Content-Type","application/json")
                        .header(SecurityConstants.HEADER_FROM,SecurityConstants.HEADER_FROM_INSIDE_VALUE)
                        .header(SessionAuthorityConstants.KEY_ID_HEADER,caller)
                        .header(SessionAuthorityConstants.SIGNED_AT_HEADER,at)
                        .header(SessionAuthorityConstants.SIGNATURE_HEADER,signature)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(proof)));
                var response = FileWork.send(client,request,1500);
                if (response.statusCode()==429 && response.headers().firstValue("X-FC-Error").filter("FileThrottled"::equals).isPresent())
                    FileWork.markThrottled();
                if (response.statusCode() != 200) throw new SessionAuthorityUnavailableException();
                R<AuthorityIdentity> result = mapper.readValue(response.body(), new com.fasterxml.jackson.core.type.TypeReference<>() {});
                if (result == null || !result.isSuccess()) throw new SessionAuthorityUnavailableException();
                return result.getData();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new SessionAuthorityUnavailableException();
            } catch (java.io.IOException invalid) { throw new SessionAuthorityUnavailableException(); }
        }

        @Override public void close() { client.close(); }
    }

    /** 资源预算来自目标环境的清单，不推断主库、业务峰值或副本数。 */
    public record Budget(int total, int reserved, int overhead, int file, int replicas) {
        public Budget {
            if (reserved <= 0 || overhead < 0 || replicas <= 0 || file <= 0 || file > 128
                    || (long)file * replicas + overhead + reserved > total)
                throw new IllegalArgumentException("Insufficient file capacity");
        }
    }

    @ConfigurationProperties("ingot.file-isolation")
    public record Limits(Budget requests, Budget jdbc, Budget redis, Map<String,String> authorityPeers) {
        public Limits {
            if (requests == null || jdbc == null || redis == null || jdbc.replicas != requests.replicas
                    || redis.replicas != requests.replicas)
                throw new IllegalArgumentException("Incomplete file capacity plan");
            authorityPeers = authorityPeers == null ? Map.of() : Map.copyOf(authorityPeers);
            if (!authorityPeers.isEmpty() && (!authorityPeers.keySet().equals(Set.of("iam","member","file"))
                    || authorityPeers.values().stream().distinct().count()!=3
                    || authorityPeers.values().stream().anyMatch(s -> !s.matches("[a-f0-9]{64}"))))
                throw new IllegalArgumentException("Invalid file authority callers");
        }
    }
}
