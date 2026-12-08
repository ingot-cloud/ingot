package com.ingot.perf.fixture;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;

/** Sends a few loopback probes in a window shared by both packaged HTTP servers. */
final class IngressClient {
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final String origin;

    IngressClient(int port) {
        origin = "http://127.0.0.1:" + port;
    }

    long window() throws Exception {
        System.out.println("ready");
        long start = Long.parseLong(new BufferedReader(new InputStreamReader(System.in)).readLine());
        waitUntil(start + 100);
        return start;
    }

    void probe(String method, String path, String stream, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(origin + path)).timeout(Duration.ofMillis(450));
        if (stream != null) request.header("X-Ingot-Perf-Arrival", stream);
        request.header("Cookie", "private-probe-cookie");
        if (method.equals("POST")) {
            request.header("Content-Type", "application/x-www-form-urlencoded");
            request.POST(HttpRequest.BodyPublishers.ofString("grant_type=refresh_token&refresh_token=private-probe-rt"));
        }
        try {
            int status = client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status != expected) throw new AssertionError("Unexpected fixture response " + status);
        } catch (HttpTimeoutException error) {
            if (expected != 0) throw error;
        }
    }

    static void waitUntil(long time) throws InterruptedException {
        Thread.sleep(Math.max(0, time - System.currentTimeMillis()));
    }
}
