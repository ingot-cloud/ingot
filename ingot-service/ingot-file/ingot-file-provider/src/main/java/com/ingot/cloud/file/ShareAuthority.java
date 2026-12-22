package com.ingot.cloud.file;

import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.Base64;

import com.ingot.cloud.file.api.FileManagement.*;
import com.ingot.framework.commons.model.bff.FileWork;
import com.ingot.framework.file.FileClient;
import com.ingot.framework.security.file.FileIsolation;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.api.FileManagement.SHARE_AUTHORITY;

/**
 * <p>通过签名内网调用复验分享创建人，不转发匿名取件者的 Cookie 或令牌。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.business.enabled","ingot.file.management-enabled"},havingValue="true")
class ShareAuthority implements AutoCloseable {
    private final FileData data;
    private final URI uri;
    private final FileClient signer;
    private final HttpClient http;

    ShareAuthority(FileData data,@Value("${ingot.file.business.iam.origin}") URI origin,
                   @Value("${ingot.file.business.iam.resolve-key}") String key,
                   @org.springframework.lang.Nullable FileIsolation.Transport transport) {
        this.data=data;
        uri=origin.resolve(SHARE_AUTHORITY);
        signer=new FileClient("file","iam",Base64.getDecoder().decode(key),data.fileClock);
        var builder=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).followRedirects(HttpClient.Redirect.NEVER);
        if (transport!=null) {
            if (!"https".equals(uri.getScheme())) throw new IllegalArgumentException("分享复核通道必须启用 HTTPS");
            builder.sslContext(transport.ssl());
        }
        http=builder.build();
    }

    Authority check(String account,String member) {
        try {
            byte[] body=data.json.writeValueAsBytes(new Creator(account,member));
            var proof=signer.sign(SHARE_AUTHORITY,body,"");
            var req=HttpRequest.newBuilder(uri).headers("Content-Type","application/json",
                    "X-FC-Caller",proof.caller(),"X-FC-Time",Long.toString(proof.timestamp()),
                    "X-FC-Nonce",proof.nonce(),"X-FC-Signature",proof.signature())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            var response=FileWork.send(http,req,1500);
            if (response.statusCode()==200) {
                var result=data.json.readTree(response.body());
                if (result.path("allowed").isBoolean()) {
                    var value=data.json.treeToValue(result,Authority.class);
                    if (!value.allowed() || value.version()!=null && value.version().matches("[0-9a-f]{64}")
                            && Instant.parse(value.until()).isAfter(data.fileClock.instant())) return value;
                }
            }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (Exception failure) { throw FileFailure.unavailable(); }
        throw FileFailure.unavailable();
    }

    @Override public void close() { http.shutdownNow(); }
}
