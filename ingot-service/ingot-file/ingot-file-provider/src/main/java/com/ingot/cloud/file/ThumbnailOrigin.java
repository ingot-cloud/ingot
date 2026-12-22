package com.ingot.cloud.file;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.*;

import com.ingot.framework.oss.common.S3Client;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * <p>派生图使用独立连接池。只接收已登记长度的对象，超时取消实际 HTTP 交换，包括慢响应体。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name="ingot.file.enabled",havingValue="true")
class ThumbnailOrigin {
    private final S3Client storage;
    private final FileConfiguration.Settings settings;
    private final HttpClient http=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    byte[] get(String path,int length,long timeout) throws Exception {
        return get(settings.bucket(),path,length,timeout);
    }

    byte[] get(String bucket,String path,int length,long timeout) throws Exception {
        long end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeout);
        URI url=URI.create(storage.getPresignedObjectUrl(bucket,path,15,TimeUnit.SECONDS));
        URI origin=URI.create(settings.endpoint());
        if (!origin.getScheme().equals(url.getScheme()) || !origin.getAuthority().equals(url.getAuthority())
                || !url.getRawPath().equals("/"+bucket+"/"+path) || url.getRawQuery()==null)
            throw new IOException("存储定位不符");
        var request=HttpRequest.newBuilder(url).timeout(Duration.ofMillis(timeout)).GET().build();
        if (end<=System.nanoTime()) throw new TimeoutException();
        CompletableFuture<HttpResponse<byte[]>> exchange=http.sendAsync(request,info->{
            if (info.statusCode()!=200 || info.headers().firstValueAsLong("Content-Length").orElse(-1)!=length)
                throw new IllegalStateException("对象长度或状态不符");
            return HttpResponse.BodySubscribers.ofByteArray();
        });
        try { return exchange.get(Math.max(0,end-System.nanoTime()),TimeUnit.NANOSECONDS).body(); }
        finally { if (!exchange.isDone()) exchange.cancel(true); }
    }

    @PreDestroy void close() { http.shutdownNow(); }
}
