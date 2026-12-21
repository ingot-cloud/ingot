package com.ingot.framework.file;

import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import com.ingot.framework.commons.model.bff.FileWork;
import feign.Request;
import feign.RequestTemplate;
import feign.Response;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FileIamChannelTest {
    private static Request post(String path) {
        return Request.create(Request.HttpMethod.POST, "http://in-service-iam" + path, Map.of(),
                new byte[]{123,125}, java.nio.charset.StandardCharsets.UTF_8, new RequestTemplate());
    }

    @Test void expiredOrUnknownFileReadsNeverUseBusinessDiscovery() throws Exception {
        var count = new AtomicInteger();
        var request = post("/inner/authorization/snapshot");
        var options = new Request.Options();
        try (var channel = new FileIamChannel(URI.create("https://127.0.0.1:1"), SSLContext.getDefault())) {
            var routed = channel.enrich((feign.Client) (req, opts) -> {
                count.incrementAndGet();
                return Response.builder().request(req).status(200).build();
            });
            assertEquals(200, routed.execute(request, options).status());
            try (var work = new FileWork(System.currentTimeMillis() - 1)) {
                for (String path : java.util.List.of("/inner/authorization/snapshot",
                        "/inner/authorization/v2/evaluate", "/inner/tenant/detailsList")) {
                    assertThrows(java.net.http.HttpTimeoutException.class,
                            () -> routed.execute(post(path), options));
                }
                for (String path : java.util.List.of("/inner/authorization/v2/preview",
                        "/inner/authorization/snapshot?x=1", "/inner/tenant/1")) {
                    assertEquals("Invalid file IAM request",
                            assertThrows(IOException.class, () -> routed.execute(post(path), options)).getMessage());
                }
                assertEquals(1, count.get());
            }
            assertEquals(200, routed.execute(request, options).status());
            assertEquals(2, count.get());
        }
    }

    @Test void requiresDedicatedHttpsOrigin() throws Exception {
        var tls = SSLContext.getDefault();
        for (String origin : java.util.List.of("http://localhost", "https://localhost/path",
                "https://localhost?x", "https://user@localhost", "https://localhost#x")) {
            assertThrows(IllegalArgumentException.class, () -> new FileIamChannel(URI.create(origin), tls));
        }
    }
}
