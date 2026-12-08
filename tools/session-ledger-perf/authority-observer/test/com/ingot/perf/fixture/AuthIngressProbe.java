package com.ingot.perf.fixture;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.file.Path;
import org.apache.catalina.startup.Tomcat;

/** Exercises the stock Tomcat request pipeline from an unchanged Auth Boot JAR. */
public final class AuthIngressProbe {
    /** Runs local token endpoint probes with inert credentials and observes real servlet responses. */
    public static void main(String[] args) throws Exception {
        var server = new Tomcat();
        server.setBaseDir(Path.of(System.getProperty("java.io.tmpdir"), "arrival-tomcat").toString());
        server.setPort(0);
        server.getConnector().setProperty("address", "127.0.0.1");
        var context = server.addContext("", null);
        Tomcat.addServlet(context, "probe", new HttpServlet() {
            @Override
            protected void service(HttpServletRequest request, HttpServletResponse response) {
                if ("slow".equals(request.getParameter("probe"))) {
                    try {
                        Thread.sleep(1_450);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                    }
                }
                response.setStatus("refused".equals(request.getParameter("probe")) ? 401 : 204);
            }
        });
        context.addServletMappingDecoded("/", "probe");
        server.start();
        try {
            var client = new IngressClient(server.getConnector().getLocalPort());
            client.probe("GET", "/ready", null, 204);
            long start = client.window();
            client.probe("POST", "/oauth2/token", "refresh", 204);
            client.probe("POST", "/oauth2/token?probe=refused", "refresh", 401);
            client.probe("POST", "/oauth2/token?probe=slow", "refresh", 0);
            client.probe("GET", "/oauth2/token", "refresh", 204);
            client.probe("POST", "/other", "refresh", 204);
            client.probe("POST", "/oauth2/token", null, 204);
            IngressClient.waitUntil(start + 3_500);
        } finally {
            server.stop();
            server.destroy();
        }
    }
}
