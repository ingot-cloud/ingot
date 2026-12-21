package com.ingot.cloud.auth.web.inner;

import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.UUID;

import com.ingot.cloud.auth.config.OrganizationJwtDecoder;
import com.ingot.cloud.auth.ledger.*;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.security.config.annotation.web.configuration.*;
import com.ingot.framework.security.file.*;
import org.springframework.context.annotation.Import;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.bind.annotation.*;

/** 仅接受 File 专用证书及独立服务签名。无命令分派能力。 */
@RestController
@Permit(mode = PermitMode.INNER)
@RequiredArgsConstructor
@ConditionalOnProperty(name = "ingot.file-channel.enabled", havingValue = "true")
@Import({FilePools.class,FileSessionAPI.Isolated.class})
@EnableConfigurationProperties({FileChannels.class, FileChannels.Sites.class})
public class FileSessionAPI {
    private final FileChannels channels;
    private final FileChannels.Sites sites;
    private final AuthorityServiceVerifier services;
    private final StringRedisTemplate redis;
    private final InnerSessionAuthorityAPI authority;
    private final OrganizationJwtDecoder decoder;
    private final LedgerBffTransactions transactions;

    @jakarta.annotation.PostConstruct
    void checkRole() {
        services.requireFileEntry();
    }

    @Bean static WebServerFactoryCustomizer<TomcatServletWebServerFactory> fileListener(FileChannels channels,
            org.springframework.beans.factory.ObjectProvider<FileIsolation.Limits> plans) {
        var plan=plans.getIfAvailable();
        return channels.listeners(false,plan==null?128:Math.min(128,plan.requests().file()+2));
    }

    @ConditionalOnProperty(name="ingot.file-isolation.enabled",havingValue="true")
    @EnableConfigurationProperties(FileIsolation.Limits.class)
    static class Isolated {
        @Bean FileAdmission authFileAdmission(FileIsolation.Limits limits) {
            if (limits.authorityPeers().isEmpty()) throw new IllegalArgumentException("Missing file authority peers");
            return new FileAdmission(limits.requests().file());
        }
    }

    @Bean static FilterRegistrationBean<Filter> restrictFileListener(FileChannels channels,
            org.springframework.beans.factory.ObjectProvider<FileAdmission> admissions,
            org.springframework.beans.factory.ObjectProvider<FileIsolation.Limits> plans) {
        var admission = admissions.getIfAvailable();
        var plan = plans.getIfAvailable();
        var registration = new FilterRegistrationBean<Filter>();
        registration.setOrder(Integer.MIN_VALUE + 10);
        registration.setFilter((req, res, chain) -> {
            var request = (HttpServletRequest) req;
            var response = (HttpServletResponse) res;
            String path = request.getRequestURI();
            boolean file = FileSession.PATH.equals(path);
            if (request.getLocalPort() != channels.controlPort()) {
                if (file || FileSession.PATH.equals(request.getServletPath())) response.setStatus(403);
                else chain.doFilter(req,res);
                return;
            }
            boolean access = plan != null && SessionAuthorityConstants.RESOLVE_ACCESS.equals(path);
            String caller = request.getHeader(SessionAuthorityConstants.KEY_ID_HEADER);
            String peer = file ? channels.peerSha256() : access && caller!=null ? plan.authorityPeers().get(caller) : null;
            if (!path.equals(request.getServletPath()) || !"POST".equals(request.getMethod())
                    || request.getQueryString()!=null || !channels.trusted(request,channels.controlPort(),peer)
                    || request.getContentLengthLong()<=0 || request.getContentLengthLong()>16384) {
                response.setStatus(403);
                return;
            }
            // 专用端口只开放会话中继和受签 AT 核验，后者仍须通过原资源服务角色校验。
            if (admission!=null) admission.run(request,response,chain);
            else chain.doFilter(req,res);
        });
        return registration;
    }

    @PostMapping(path = FileSession.PATH, consumes = "application/json", produces = "application/json")
    public ResponseEntity<R<?>> session(HttpServletRequest request, @RequestBody byte[] bytes) {
        FileSession.Request input;
        try {
            String nonce = unique(request, FileSession.NONCE);
            if (!channels.trusted(request, channels.controlPort()) || !UUID.fromString(nonce).toString().equals(nonce)
                    || !FileSession.CALLER.equals(unique(request, SessionAuthorityConstants.KEY_ID_HEADER))
                    || unique(request, SessionAuthorityConstants.SIGNED_AT_HEADER).isBlank()
                    || unique(request, SessionAuthorityConstants.SIGNATURE_HEADER).isBlank()
                    || services.verify(request, FileSession.proof(nonce, bytes)) != AuthorityServiceRole.FILE_ENTRY)
                return denied();
            input = FileSession.decode(bytes, FileSession.Request.class);
            input.application(sites.apps());
            // 跨密钥代次也不接受同一 nonce。覆盖正负时差、边界秒及登记耗时。
            var first = redis.opsForValue().setIfAbsent("in:authority:auth:file-entry:" + nonce, "1",
                    Duration.ofSeconds(2 * SessionAuthorityConstants.SIGNATURE_WINDOW_SECONDS + 2));
            if (first == null) return failure(BffErrorCode.AUTH_UNAVAILABLE);
            if (!first) return denied();
        } catch (IOException | IllegalArgumentException | BizException invalid) { return denied(); }
        try {
            var result = transactions.fileSession(input, (token, online) -> authority.identity(decoder.decode(token), online));
            return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(R.ok(result));
        } catch (JwtException invalid) { return failure(BffErrorCode.TOKEN_INVALID); }
        catch (BizException invalid) {
            var code = BffErrorCode.find(invalid.getCode());
            return failure(code == BffErrorCode.CONTEXT_CHANGED || code == BffErrorCode.TOKEN_INVALID
                    ? code : BffErrorCode.AUTH_UNAVAILABLE);
        }
    }

    private static String unique(HttpServletRequest request, String name) {
        var headers = Collections.list(request.getHeaders(name));
        if (headers.size() != 1) throw new IllegalArgumentException();
        return headers.getFirst();
    }
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<R<?>> unavailable() { return failure(BffErrorCode.AUTH_UNAVAILABLE); }
    private ResponseEntity<R<?>> denied() { return failure(BffErrorCode.IDENTITY_UNAVAILABLE); }
    private ResponseEntity<R<?>> failure(BffErrorCode code) {
        return ResponseEntity.status(code.getHttpStatus()).cacheControl(org.springframework.http.CacheControl.noStore())
                .body(R.error(code.getCode(), code.getText()));
    }
}
