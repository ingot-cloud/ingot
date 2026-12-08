package com.ingot.perf.fixture;

import java.time.Duration;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

/** Exercises the stock reactive HTTP adapter from an unchanged Gateway Boot JAR. */
public final class GatewayIngressProbe {
    /** Runs local success, refusal, untagged and timeout probes. */
    public static void main(String[] args) throws Exception {
        var adapter = new HttpWebHandlerAdapter(exchange -> {
            String path = exchange.getRequest().getURI().getPath();
            if (path.equals("/slow")) return Mono.delay(Duration.ofMillis(1_450)).then(exchange.getResponse().setComplete());
            if (path.equals("/refused")) exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
            return exchange.getResponse().setComplete();
        });
        var server = HttpServer.create().host("127.0.0.1").port(0)
                .handle(new ReactorHttpHandlerAdapter(adapter)).bindNow();
        try {
            var client = new IngressClient(server.port());
            client.probe("GET", "/ready", null, 200);
            long start = client.window();
            client.probe("GET", "/ok?private-query=probe", "gateway", 200);
            client.probe("GET", "/refused", "gateway", 403);
            client.probe("GET", "/slow", "gateway", 0);
            client.probe("GET", "/actuator/health", null, 200);
            IngressClient.waitUntil(start + 3_500);
        } finally {
            server.disposeNow();
        }
    }
}
