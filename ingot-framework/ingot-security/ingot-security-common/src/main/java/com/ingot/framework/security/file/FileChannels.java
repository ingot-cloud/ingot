package com.ingot.framework.security.file;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.List;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import com.ingot.framework.commons.model.bff.BffAppRegistration;
import com.ingot.framework.commons.utils.BffOriginPolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.catalina.connector.Connector;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;

/** 只在 Auth 和 File 显式装配。专用监听要求客户端证书，业务端口永远不接受入口证明。 */
@ConfigurationProperties("ingot.file-channel")
public record FileChannels(int controlPort, int dataPort, String keyStore, String trustStore, String password,
                           String peerSha256, String authOrigin, String entrySecret) {
    @Override public String toString() { return "FileChannels[redacted]"; }

    @ConfigurationProperties("ingot.bff")
    public record Sites(List<BffAppRegistration> apps) {
        public Sites { BffOriginPolicy.validate(apps, true); apps = List.copyOf(apps); }
    }

    public WebServerFactoryCustomizer<TomcatServletWebServerFactory> listeners(boolean data) {
        return listeners(data,128);
    }

    public WebServerFactoryCustomizer<TomcatServletWebServerFactory> listeners(boolean data,int workers) {
        if (workers < 1 || workers > 128 || controlPort <= 0 || data && (dataPort <= 0 || dataPort == controlPort)
                || peerSha256 == null || !peerSha256.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Invalid file listener");
        return factory -> {
            factory.addAdditionalTomcatConnectors(connector(controlPort, workers));
            if (data) factory.addAdditionalTomcatConnectors(connector(dataPort, 128));
        };
    }

    private Connector connector(int port,int workers) {
        var connector = new Connector("org.apache.coyote.http11.Http11NioProtocol");
        connector.setPort(port);
        connector.setScheme("https");
        connector.setSecure(true);
        connector.setProperty("SSLEnabled", "true");
        connector.setProperty("maxThreads", Integer.toString(workers));
        connector.setProperty("minSpareThreads", Integer.toString(Math.min(4,workers)));
        connector.setProperty("maxConnections", Integer.toString(workers+32));
        connector.setProperty("maxQueueSize", "32");
        connector.setProperty("acceptCount", "32");
        connector.setProperty("connectionTimeout", "15000");
        var tls = new SSLHostConfig();
        tls.setCertificateVerification("required");
        tls.setTruststoreFile(trustStore);
        tls.setTruststoreType("PKCS12");
        tls.setTruststorePassword(password);
        var cert = new SSLHostConfigCertificate(tls, SSLHostConfigCertificate.Type.UNDEFINED);
        cert.setCertificateKeystoreFile(keyStore);
        cert.setCertificateKeystoreType("PKCS12");
        cert.setCertificateKeystorePassword(password);
        tls.addCertificate(cert);
        connector.addSslHostConfig(tls);
        return connector;
    }

    public boolean trusted(HttpServletRequest request, int port) {
        return trusted(request, port, peerSha256);
    }

    public boolean trusted(HttpServletRequest request, int port, String fingerprint) {
        if (fingerprint == null || !fingerprint.matches("[a-f0-9]{64}") || !request.isSecure() || request.getLocalPort() != port || port <= 0
                || !(request.getAttribute("jakarta.servlet.request.X509Certificate") instanceof X509Certificate[] chain)
                || chain.length == 0) return false;
        try {
            chain[0].checkValidity();
            return MessageDigest.isEqual(HexFormat.of().parseHex(fingerprint),
                    MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded()));
        } catch (java.security.GeneralSecurityException failure) { return false; }
    }

    public SSLContext client() throws java.security.GeneralSecurityException, IOException {
        var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(store(keyStore), password.toCharArray());
        var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(store(trustStore));
        var context = SSLContext.getInstance("TLS");
        context.init(km.getKeyManagers(), tm.getTrustManagers(), null);
        return context;
    }

    private KeyStore store(String path) throws java.security.GeneralSecurityException, IOException {
        var store = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(Path.of(path))) { store.load(input, password.toCharArray()); }
        return store;
    }
}
