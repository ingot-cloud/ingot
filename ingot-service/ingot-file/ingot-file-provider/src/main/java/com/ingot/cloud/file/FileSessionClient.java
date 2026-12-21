package com.ingot.cloud.file;

import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;

import com.ingot.framework.commons.constants.*;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.commons.utils.SessionAuthoritySignature;
import com.ingot.framework.security.file.FileChannels;

/** 使用专用客户端证书和签名。禁止重定向、跨请求缓存与自动身份回退。 */
final class FileSessionClient {
    private final HttpClient client;
    private final URI endpoint;
    private final String secret;
    private final Clock clock;

    FileSessionClient(FileChannels config, Clock clock, String resourceKey, String edgeKey) throws Exception {
        URI origin = URI.create(config.authOrigin());
        if (!"https".equals(origin.getScheme()) || origin.getHost() == null || origin.getUserInfo() != null
                || !origin.getPath().isEmpty() || origin.getQuery() != null || origin.getFragment() != null)
            throw new IllegalArgumentException("Invalid authority endpoint");
        secret = config.entrySecret();
        SessionAuthoritySignature.validate(secret);
        if (secret.equals(resourceKey) || secret.equals(edgeKey)) throw new IllegalArgumentException("Reused file entry key");
        this.clock = clock;
        endpoint = origin.resolve(FileSession.PATH);
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).sslContext(config.client())
                .connectTimeout(Duration.ofMillis(500)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    private record Reply(String code, String message, FileSession.Result data, Boolean success) {
        @Override public String toString() { return "FileSessionReply[redacted]"; }
    }

    FileSession.Result resolve(FileSession.Request input, BffAppRegistration app) {
        try {
            String now = clock.instant().toString();
            byte[] bytes = FileSession.encode(input);
            String nonce = UUID.randomUUID().toString();
            String signature = SessionAuthoritySignature.sign(secret, FileSession.CALLER, now, "POST",
                    FileSession.PATH, FileSession.proof(nonce, bytes));
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofMillis(1500))
                    .header("Content-Type", "application/json")
                    .header(SecurityConstants.HEADER_FROM, SecurityConstants.HEADER_FROM_INSIDE_VALUE)
                    .header(SessionAuthorityConstants.KEY_ID_HEADER, FileSession.CALLER)
                    .header(SessionAuthorityConstants.SIGNED_AT_HEADER, now)
                    .header(SessionAuthorityConstants.SIGNATURE_HEADER, signature).header(FileSession.NONCE, nonce)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes));
            var response = com.ingot.framework.commons.model.bff.FileWork.send(client, request, 1500);
            if (response.statusCode() == 429 && response.headers().firstValue("X-FC-Error").filter("FileThrottled"::equals).isPresent())
                throw new FileFailure(429, "FileThrottled");
            var reply = FileSession.decode(response.body(), Reply.class);
            if (response.statusCode() == 401 && BffErrorCode.TOKEN_INVALID.getCode().equals(reply.code()))
                throw new FileFailure(401, "IdentityInvalid");
            if (response.statusCode() == 409 && BffErrorCode.CONTEXT_CHANGED.getCode().equals(reply.code()))
                throw new FileFailure(409, "BFF_CONTEXT_CHANGED");
            if (response.statusCode() != 200 || !"S0200".equals(reply.code()) || Boolean.FALSE.equals(reply.success()))
                throw FileFailure.unavailable();
            validate(input, app, reply.data(), clock.instant());
            return reply.data();
        } catch (FileFailure failure) { throw failure; }
        catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw FileFailure.unavailable();
        } catch (Exception unavailable) { throw FileFailure.unavailable(); }
    }

    static void validate(FileSession.Request input, BffAppRegistration app, FileSession.Result value, Instant now) {
        if (value == null || !input.requestId().equals(value.requestId()) || !input.appId().equals(value.appId())
                || !app.getDomain().getValue().equals(value.domain()) || !app.getOauthClientId().equals(value.clientId())
                || !UserTypeEnum.ADMIN.getValue().equals(value.userType()) || !Objects.equals(input.contextVersion(), value.contextVersion())
                || value.sid() == null || value.sid().isBlank() || value.accessToken() == null || value.accessToken().isBlank()
                || !decimal(value.userId()) || !decimal(value.sessionGeneration()) || !value.deadline().isAfter(now)
                || (BffConstants.APP_TENANT.equals(input.appId()) ? !decimal(value.tenantId()) : value.tenantId() != null))
            throw FileFailure.unavailable();
    }

    private static boolean decimal(String value) {
        return value != null && value.matches("0|[1-9][0-9]{0,18}") && Long.parseLong(value) >= 0;
    }
}
