package com.ingot.framework.security.crypto.h2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import com.ingot.framework.security.crypto.annotation.InCryptoHybridContext;
import com.ingot.framework.security.crypto.model.CryptoErrorCode;
import com.ingot.framework.security.replay.DefaultReplayGuard;
import com.ingot.framework.security.replay.ReplayErrorCode;
import com.ingot.framework.security.replay.ReplayProperties;
import com.ingot.framework.security.replay.store.NonceStore;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;

class H2TransportFilterTest {

    @Test
    void refusesFreshRequestWithExpiredManifestBeforeNonceOrBusiness() throws Exception {
        long now = System.currentTimeMillis();
        AtomicLong clock = new AtomicLong(now / 1000L);
        H2TestMaterial material = H2TestMaterial.sm2(clock.get());
        var keys = new H2KeyMaterial(new H2KeySetRegistry(material.properties, clock::get));
        CapturingStore store = new CapturingStore();
        var replay = new ReplayProperties();
        var handler = new HandlerMethod(new Sample(), Sample.class.getDeclaredMethod("marked"));
        var filter = new H2TransportFilter(material.properties, keys, new DefaultReplayGuard(replay, store),
                replay, ignored -> handler);
        byte[] cek = new byte[16];
        byte[] nonce = new byte[16];
        byte[] wrapped = Sm2Envelope.wrap(material.sm2Public, cek, new SecureRandom());
        String timestamp = Long.toString(now);
        byte[] context = RequestContext.build(SuiteId.SM2_SM4GCM, "k-test", wrapped, nonce, timestamp,
                "POST", "/v1/me/password", "a=1", "1");
        byte[] wire = ContentCrypto.sealRequest(SuiteId.SM2_SM4GCM, cek, "k-test", nonce, context,
                new byte[12], new byte[0]);
        clock.addAndGet(Duration.ofHours(1).toSeconds());
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request(wire, nonce, timestamp, wrapped), response, (req, res) -> fail("expired"));
        assertTrue(response.getContentAsString().contains(CryptoErrorCode.CRYPTO_UNAVAILABLE.getCode()));
        assertNull(response.getHeader(H2RequestAuthenticator.HEADER_MODE));
        assertTrue(store.seen.isEmpty());
    }

    @Test
    void encryptsBothDirectionsAndRejectsReplayWithoutConsumingABrokenRequest() throws Exception {
        long now = System.currentTimeMillis();
        H2TestMaterial material = H2TestMaterial.sm2(now / 1000L);
        material.properties.getHybrid().setGatewayPrefix("/iam");
        CapturingStore store = new CapturingStore();
        ReplayProperties replay = new ReplayProperties();
        replay.setFailOpen(true);
        H2TransportFilter filter = filter(material, replay, store, true);
        byte[] cek = new byte[16];
        cek[0] = 4;
        byte[] wrapped = Sm2Envelope.wrap(material.sm2Public, cek, new SecureRandom());
        byte[] nonce = new byte[16];
        nonce[0] = 8;
        String timestamp = Long.toString(now);
        byte[] plain = "{\"password\":\"secret\"}".getBytes(StandardCharsets.UTF_8);
        byte[] context = RequestContext.build(SuiteId.SM2_SM4GCM, "k-test", wrapped, nonce, timestamp,
                "POST", "/iam/v1/me/password", "a=1", "1");
        byte[] wire = ContentCrypto.sealRequest(SuiteId.SM2_SM4GCM, cek, "k-test", nonce, context,
                new byte[12], plain);

        byte[] broken = wire.clone();
        broken[broken.length - 1] ^= 0x01;
        MockHttpServletResponse rejected = new MockHttpServletResponse();
        filter.doFilter(request(broken, nonce, timestamp, wrapped), rejected,
                (req, res) -> res.getWriter().write("should-not-run"));
        assertEquals(500, rejected.getStatus());
        assertNull(rejected.getHeader(H2RequestAuthenticator.HEADER_MODE));
        assertTrue(rejected.getContentAsString().contains(CryptoErrorCode.CRYPTO_INTEGRITY_ERROR.getCode()));
        assertEquals(0, store.seen.size());

        H2TransportFilter unavailable = filter(material, replay, (key, ttl) -> {
            throw new IllegalStateException("store offline");
        }, true);
        MockHttpServletResponse denied = new MockHttpServletResponse();
        unavailable.doFilter(request(wire, nonce, timestamp, wrapped), denied,
                (req, res) -> fail("nonce store failure must stop the request"));
        assertEquals(500, denied.getStatus());
        assertNull(denied.getHeader(H2RequestAuthenticator.HEADER_MODE));
        assertTrue(denied.getContentAsString().contains(ReplayErrorCode.REPLAY_STORE_UNAVAILABLE.getCode()));

        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request(wire, nonce, timestamp, wrapped), response, (req, res) -> {
            HttpServletResponse http = (HttpServletResponse) res;
            assertArrayEquals(plain, req.getInputStream().readAllBytes());
            assertEquals("application/json", req.getContentType());
            http.setStatus(200);
            http.getWriter().write("{\"ok\":true}");
        });
        assertEquals(RequestContext.CONTENT_TYPE, response.getContentType());
        assertEquals("h2", response.getHeader(H2RequestAuthenticator.HEADER_MODE));
        assertEquals("k-test", response.getHeader(H2RequestAuthenticator.HEADER_KID));
        assertNull(response.getHeader(H2RequestAuthenticator.HEADER_NEXT));
        assertEquals(Duration.ofMinutes(10), store.ttl);
        byte[] responseAad = RequestContext.responseAad(SuiteId.SM2_SM4GCM, context, 200, "k-test", "");
        assertArrayEquals("{\"ok\":true}".getBytes(StandardCharsets.UTF_8),
                ContentCrypto.openResponse(SuiteId.SM2_SM4GCM, cek, "k-test", nonce, responseAad, response.getContentAsByteArray()));

        MockHttpServletResponse replayed = new MockHttpServletResponse();
        filter.doFilter(request(wire, nonce, timestamp, wrapped), replayed,
                (req, res) -> res.getWriter().write("again"));
        assertEquals(500, replayed.getStatus());
        assertNull(replayed.getHeader(H2RequestAuthenticator.HEADER_MODE));
        assertTrue(replayed.getContentAsString().contains(ReplayErrorCode.REPLAY_NONCE_DUPLICATE.getCode()));
    }

    @Test
    void encryptsTheResponseWhenTheControllerThrowsAfterAuthentication() throws Exception {
        long now = System.currentTimeMillis();
        H2TestMaterial material = H2TestMaterial.sm2(now / 1000L);
        H2TransportFilter filter = filter(material, new ReplayProperties(), new CapturingStore(), true);
        byte[] cek = new byte[16];
        cek[0] = 6;
        byte[] wrapped = Sm2Envelope.wrap(material.sm2Public, cek, new SecureRandom());
        byte[] nonce = new byte[16];
        nonce[0] = 9;
        String timestamp = Long.toString(now);
        byte[] context = RequestContext.build(SuiteId.SM2_SM4GCM, "k-test", wrapped, nonce, timestamp,
                "POST", "/v1/me/password", "a=1", "1");
        byte[] wire = ContentCrypto.sealRequest(SuiteId.SM2_SM4GCM, cek, "k-test", nonce, context, new byte[12], new byte[0]);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThrows(IllegalStateException.class, () -> filter.doFilter(
                request(wire, nonce, timestamp, wrapped), response, (req, res) -> {
                    throw new IllegalStateException("boom");
                }));
        assertEquals("h2", response.getHeader(H2RequestAuthenticator.HEADER_MODE));
        byte[] responseAad = RequestContext.responseAad(SuiteId.SM2_SM4GCM, context, 200, "k-test", "");
        assertArrayEquals(new byte[0], ContentCrypto.openResponse(SuiteId.SM2_SM4GCM, cek, "k-test", nonce,
                responseAad, response.getContentAsByteArray()));
    }

    @Test
    void rejectsTagAloneOnAnUnmarkedRoute() throws Exception {
        H2TransportFilter filter = filter(H2TestMaterial.sm2(System.currentTimeMillis() / 1000L),
                new ReplayProperties(), new CapturingStore(), false);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/open");
        request.addHeader("in-crypto-tag", Base64Url.encode(new byte[28]));
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("unexpected controller call"));
        assertEquals(500, response.getStatus());
        assertNull(response.getHeader(H2RequestAuthenticator.HEADER_MODE));
        assertTrue(response.getContentAsString().contains(CryptoErrorCode.CRYPTO_MALFORMED.getCode()));
    }

    @Test
    void rejectsAmbiguousOrMalformedGetBeforeAcquiringNonce() throws Exception {
        CapturingStore store = new CapturingStore();
        H2TransportFilter filter = filter(H2TestMaterial.sm2(System.currentTimeMillis() / 1000L),
                new ReplayProperties(), store, true);
        String tag = Base64Url.encode(new byte[28]);
        for (String variant : List.of("missing", "duplicate", "body", "length", "encoding", "post")) {
            MockHttpServletRequest request = request(new byte[0], new byte[16],
                    Long.toString(System.currentTimeMillis()), new byte[113]);
            if (!"post".equals(variant)) request.setMethod("GET");
            if ("body".equals(variant)) request.setContent(new byte[1]);
            if (!"missing".equals(variant)) {
                request.addHeader(H2RequestAuthenticator.HEADER_TAG, switch (variant) {
                    case "length" -> tag.substring(1);
                    case "encoding" -> tag.substring(1) + "=";
                    default -> tag;
                });
            }
            if ("duplicate".equals(variant)) request.addHeader(H2RequestAuthenticator.HEADER_TAG, tag);
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> fail(variant));
            CryptoErrorCode code = "missing".equals(variant)
                    ? CryptoErrorCode.CRYPTO_HEADER_MISSING : CryptoErrorCode.CRYPTO_MALFORMED;
            assertTrue(response.getContentAsString().contains(code.getCode()), variant);
        }
        assertEquals(0, store.seen.size());
    }

    private static H2TransportFilter filter(H2TestMaterial material, ReplayProperties replay, NonceStore store, boolean marked)
            throws Exception {
        Method method = marked ? Sample.class.getDeclaredMethod("marked") : Sample.class.getDeclaredMethod("open");
        HandlerMethod handler = new HandlerMethod(new Sample(), method);
        return new H2TransportFilter(material.properties, new H2KeyMaterial(new H2KeySetRegistry(material.properties,
                () -> System.currentTimeMillis() / 1000L)), new DefaultReplayGuard(replay, store), replay,
                request -> handler);
    }

    private static MockHttpServletRequest request(byte[] body, byte[] nonce, String timestamp, byte[] wrapped) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/me/password");
        request.setQueryString("a=1");
        request.setContentType(RequestContext.CONTENT_TYPE);
        request.setContent(body);
        request.addHeader(H2RequestAuthenticator.HEADER_MODE, "h2");
        request.addHeader(H2RequestAuthenticator.HEADER_KID, "k-test");
        request.addHeader(H2RequestAuthenticator.HEADER_WRAPPED, Base64Url.encode(wrapped));
        request.addHeader(H2RequestAuthenticator.HEADER_NONCE, Base64Url.encode(nonce));
        request.addHeader(H2RequestAuthenticator.HEADER_TIMESTAMP, timestamp);
        request.addHeader("In-Bff-Context-Version", "1");
        return request;
    }

    private static final class CapturingStore implements NonceStore {
        private final Set<String> seen = new HashSet<>();
        private Duration ttl;

        @Override
        public boolean tryAcquire(String key, Duration ttl) {
            this.ttl = ttl;
            return seen.add(key);
        }
    }

    private static final class Sample {
        @InCryptoHybridContext
        public void marked() {
        }

        public void open() {
        }
    }
}
