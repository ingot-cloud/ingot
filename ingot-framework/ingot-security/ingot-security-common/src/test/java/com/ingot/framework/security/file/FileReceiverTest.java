package com.ingot.framework.security.file;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.security.*;
import java.util.HexFormat;
import java.util.concurrent.*;
import com.ingot.framework.commons.model.bff.FileWork;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import static org.junit.jupiter.api.Assertions.*;

/** 使用临时证书和两个真实监听，验证过载不转移到业务连接组。 */
class FileReceiverTest {
    private static final String STATUS="/inner/file/v1/app/status";

    static FileChannels temporaryChannels(Path dir) throws Exception {
        Path store=dir.resolve("test.p12");
        String password=java.util.UUID.randomUUID().toString();
        var generate=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","keytool").toString(),
                "-genkeypair","-keystore",store.toString(),"-alias","local","-storepass:env","TEST_PIN",
                "-storetype","PKCS12","-keyalg","EC","-dname","CN=localhost","-ext","SAN=ip:127.0.0.1","-validity","1");
        generate.environment().put("TEST_PIN",password);
        assertEquals(0,generate.start().waitFor());
        var cert=KeyStore.getInstance(store.toFile(),password.toCharArray()).getCertificate("local");
        var trust=KeyStore.getInstance("PKCS12");
        trust.load(null,null);
        trust.setCertificateEntry("trusted",cert);
        var ca=dir.resolve("trust.p12");
        try (var out=java.nio.file.Files.newOutputStream(ca)) { trust.store(out,password.toCharArray()); }
        var pin=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
        int port;
        var local=InetAddress.getByName("127.0.0.1");
        try (var socket=new ServerSocket(0,1,local)) { port=socket.getLocalPort(); }
        return new FileChannels(port,0,store.toString(),ca.toString(),password,pin,"https://127.0.0.1:"+port,null);
    }

    @Test void onlyDedicatedConnectorCarriesFileWork(@TempDir Path dir) throws Exception {
        var channels=temporaryChannels(dir);
        int port=channels.controlPort();
        var local=InetAddress.getByName("127.0.0.1");
        var factory=new TomcatServletWebServerFactory(0);
        factory.setAddress(local);
        factory.setBaseDirectory(dir.resolve("tomcat").toFile());
        var receiver=new FileReceiver();
        var budget=new FileIsolation.Budget(4,2,1,1,1);
        receiver.sourceListener(channels,new FileIsolation.Limits(budget,budget,budget,null)).customize(factory);
        var gate=new FileAdmission(1);
        var busy=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var server=factory.getWebServer(context->{
            context.addFilter("receiver",receiver.sourceReceiver(channels,gate,"in-service-member","").getFilter())
                    .addMappingForUrlPatterns(null,false,"/*");
            context.addServlet("receiver-test",new HttpServlet() {
                @Override public void service(HttpServletRequest req,HttpServletResponse res) throws IOException {
                    if (STATUS.equals(req.getRequestURI())) {
                        if (!FileWork.active()) { res.setStatus(500); return; }
                        busy.countDown();
                        try { release.await(5,TimeUnit.SECONDS); }
                        catch (InterruptedException aborted) { Thread.currentThread().interrupt(); }
                    } else if (FileWork.active()) { res.setStatus(500); return; }
                    res.setStatus(200);
                }
            }).addMapping("/");
        });
        try (var client=HttpClient.newBuilder().sslContext(channels.client()).build()) {
            server.start();
            String normal="http://127.0.0.1:"+server.getPort();
            String file="https://127.0.0.1:"+port;
            var discard=HttpResponse.BodyHandlers.discarding();
            assertEquals(403,client.send(post(normal+STATUS),discard).statusCode());
            assertEquals(403,client.send(post(file+"/business"),discard).statusCode());
            var first=client.sendAsync(post(file+STATUS),discard);
            assertTrue(busy.await(3,TimeUnit.SECONDS));
            assertEquals(429,client.send(post(file+STATUS),discard).statusCode());
            assertEquals(200,client.send(post(normal+"/business"),discard).statusCode());
            release.countDown();
            assertEquals(200,first.get(3,TimeUnit.SECONDS).statusCode());
            assertEquals(200,client.send(post(file+STATUS),discard).statusCode());
            assertEquals(0,gate.usage().active());
        } finally {
            release.countDown();
            server.stop();
            server.destroy();
        }
    }

    @Test void iamChecksPurposeAndPeerBeforeTakingAFileSlot(@TempDir Path dir) throws Exception {
        var channels = temporaryChannels(dir);
        var gate = new FileAdmission(1);
        var receiver = new FileReceiver();
        var memberPin = "1".repeat(64);
        assertThrows(IllegalArgumentException.class,
                () -> receiver.sourceReceiver(channels, gate, "in-service-iam", channels.peerSha256()));
        var iam = receiver.sourceReceiver(channels, gate, "in-service-iam", memberPin).getFilter();
        var member = receiver.sourceReceiver(channels, gate, "in-service-member", "").getFilter();
        var cert = org.mockito.Mockito.mock(java.security.cert.X509Certificate.class);
        var store = KeyStore.getInstance(Path.of(channels.keyStore()).toFile(), channels.password().toCharArray());
        var fileCert = (java.security.cert.X509Certificate) store.getCertificate("local");
        String snapshot = "/inner/authorization/snapshot";
        int port = channels.controlPort();
        assertEquals(200, post(iam, port, snapshot, fileCert, true));
        assertEquals(403, post(iam, port, snapshot, fileCert, false));
        assertEquals(403, post(iam, port, "/inner/authorization/v2/evaluate", fileCert, true));
        assertEquals(403, post(iam, port, "/inner/tenant/detailsList", fileCert, true));
        assertEquals(403, post(member, port, snapshot, fileCert, true));
        assertEquals(403, post(iam, port + 1, snapshot, fileCert, true));
        assertEquals(200, post(iam, port + 1, snapshot, fileCert, false));
        assertEquals(1, gate.usage().accepted());
        org.mockito.Mockito.when(cert.getEncoded()).thenReturn(new byte[]{1,2,3});
        String pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
        var nested = receiver.sourceReceiver(channels, gate, "in-service-iam", pin).getFilter();
        assertEquals(403, post(nested, port, STATUS, cert, true));
        for (var path : FileReceiver.IAM_READS) assertEquals(200, post(nested, port, path, cert, true));
        assertEquals(4, gate.usage().accepted());
        assertEquals(0, gate.usage().active());
    }

    private static int post(Filter filter, int port, String path, java.security.cert.X509Certificate cert,
            boolean file) throws Exception {
        var request = new org.springframework.mock.web.MockHttpServletRequest("POST", path);
        var response = new org.springframework.mock.web.MockHttpServletResponse();
        request.setLocalPort(port);
        request.setSecure(true);
        request.setServletPath(path);
        request.setContent(new byte[]{123,125});
        request.setAttribute("jakarta.servlet.request.X509Certificate", new java.security.cert.X509Certificate[]{cert});
        if (file) request.addHeader(FileWork.DEADLINE, Long.toString(System.currentTimeMillis()+1500));
        filter.doFilter(request, response, (req,res) -> assertEquals(file, FileWork.active()));
        return response.getStatus();
    }

    private static HttpRequest post(String target) {
        return HttpRequest.newBuilder(URI.create(target)).timeout(java.time.Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
    }
}
