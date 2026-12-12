package com.ingot.cloud.gateway.filter.auth.internal;

import java.time.Instant;
import com.ingot.framework.commons.utils.SecretPolicy;
import com.ingot.framework.commons.constants.*;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.commons.utils.SessionAuthoritySignature;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

/**
 * <p>网关非阻塞权威客户端；故障503，禁止读取Redis或自动重放业务写操作。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
@EnableConfigurationProperties(SessionAuthorityClientProperties.class)
public class ReactiveSessionAuthority {
    private static final ParameterizedTypeReference<R<BffLedgerResult>> BFF = new ParameterizedTypeReference<>() { };
    private static final ParameterizedTypeReference<R<AuthorityIdentity>> ACCESS = new ParameterizedTypeReference<>() { };
    private final SessionAuthorityClientProperties properties;
    private final WebClient client;
    /** 显式配置内部Auth负载均衡地址，默认客户端不做重试。 */
    public ReactiveSessionAuthority(SessionAuthorityClientProperties properties) {
        properties.validate(); this.properties = properties;
        var transport = reactor.netty.http.client.HttpClient.create()
                .option(io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(properties.getConnectTimeout().toMillis()))
                .responseTimeout(properties.getReadTimeout());
        client = WebClient.builder().baseUrl(properties.getBaseUrl().toString())
                .clientConnector(new org.springframework.http.client.reactive.ReactorClientHttpConnector(transport)).build();
    }
    /** 实际Cookie、应用及指纹由Auth核对后才能中继。 */
    public Mono<BffLedgerResult> bff(BffLedgerCommand command) { return post(SessionAuthorityConstants.BFF_COMMAND, command, BFF); }
    /** 只有实际登记的AT才能返回当前身份，签名和sid都由Auth验证。 */
    public Mono<AuthorityIdentity> access(String token, String sid) {
        return Mono.defer(() -> {
            if (!SecretPolicy.permittedHeader(token)) return Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
            return post(SessionAuthorityConstants.RESOLVE_ACCESS, new AuthorityAccessProof(token, sid), ACCESS)
                    .filter(identity -> SecretPolicy.permittedHeader(token))
                    .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED)));
        }).onErrorMap(IllegalStateException.class, failure -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
    }
    private <T> Mono<T> post(String path, Object body, ParameterizedTypeReference<R<T>> type) {
        return Mono.defer(() -> {
            String at = Instant.now().toString();
            return client.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                    .header(SecurityConstants.HEADER_FROM, SecurityConstants.HEADER_FROM_INSIDE_VALUE)
                    .header(SessionAuthorityConstants.KEY_ID_HEADER, properties.getClientId())
                    .header(SessionAuthorityConstants.SIGNED_AT_HEADER, at)
                    .header(SessionAuthorityConstants.SIGNATURE_HEADER, SessionAuthoritySignature.sign(properties.getClientSecret(), properties.getClientId(), at, HttpMethod.POST.name(), path, body))
                    .bodyValue(body).retrieve()
                    .onStatus(HttpStatusCode::isError, response -> Mono.just(new ResponseStatusException(
                            response.statusCode().value() == HttpStatus.UNAUTHORIZED.value() || response.statusCode().value() == HttpStatus.FORBIDDEN.value()
                                    ? HttpStatus.UNAUTHORIZED : HttpStatus.SERVICE_UNAVAILABLE)))
                    .bodyToMono(type).timeout(properties.getReadTimeout())
                    .flatMap(response -> response.isSuccess() ? Mono.justOrEmpty(response.getData()) : Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)))
                    .onErrorMap(error -> error instanceof ResponseStatusException ? error : new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
        });
    }
}
