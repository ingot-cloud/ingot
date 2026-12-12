package com.ingot.cloud.bff.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.ingot.cloud.bff.model.dto.BffLoginDTO;
import com.ingot.cloud.bff.service.BffAuthService;
import com.ingot.framework.commons.constants.BffConstants;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.commons.utils.crypto.RSAUtil;
import com.ingot.framework.core.error.GlobalExceptionHandlerResolver;
import com.ingot.framework.security.crypto.InCryptoProperties;
import com.ingot.framework.security.crypto.h2.Base64Url;
import com.ingot.framework.security.crypto.h2.CompactJws;
import com.ingot.framework.security.crypto.h2.ContentCrypto;
import com.ingot.framework.security.crypto.h2.H2KeyMaterial;
import com.ingot.framework.security.crypto.h2.H2KeySetRegistry;
import com.ingot.framework.security.crypto.h2.H2RequestAuthenticator;
import com.ingot.framework.security.crypto.h2.H2TransportFilter;
import com.ingot.framework.security.crypto.h2.RequestContext;
import com.ingot.framework.security.crypto.h2.RsaOaep;
import com.ingot.framework.security.crypto.h2.SuiteId;
import com.ingot.framework.security.crypto.model.CryptoErrorCode;
import com.ingot.framework.security.replay.DefaultReplayGuard;
import com.ingot.framework.security.replay.ReplayErrorCode;
import com.ingot.framework.security.replay.ReplayProperties;
import com.ingot.framework.security.replay.store.NonceStore;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.method.HandlerMethod;

/**
 * 平台登录和租户登录只接受本入口的 h2 密文。
 * 口令明文留在认证通过后的请求里，坏报文、串入口、改查询串和重放都不进入登录。
 */
class BffLoginEncryptionTest {
    private static final String KID = "h2-endpoint";
    private static final String QUERY = "a=1";
    private static final String CHANGED_QUERY = "a=2";
    private static final String REQUEST_MARKER = "plain-secret-marker";
    private static final String RESPONSE_MARKER = "response-secret-marker";

    private KeyPair keyPair;
    private MockMvc mvc;
    private BffAuthService auth;
    private List<Target> targets;

    @BeforeEach
    void setup() throws Exception {
        auth = mock(BffAuthService.class);
        doReturn(R.ok(Map.of("marker", RESPONSE_MARKER))).when(auth).login(any(), any(), any(), any());
        BffAuthAPI api = new BffAuthAPI(auth);
        Map<String, HandlerMethod> methods = Map.of(
                BffConstants.PLATFORM_LOGIN, handler(api, "platformLogin"),
                BffConstants.TENANT_LOGIN, handler(api, "tenantLogin"));
        mvc = mvc(methods, api);
        targets = List.of(
                new Target("平台登录", BffConstants.PLATFORM_LOGIN, BffConstants.ENTRY_PLATFORM, BffConstants.TENANT_LOGIN),
                new Target("租户登录", BffConstants.TENANT_LOGIN, BffConstants.ENTRY_TENANT, BffConstants.PLATFORM_LOGIN));
    }

    @Test
    void wholeMessageRoundTripsAndKeepsThePasswordOffTheWire() throws Exception {
        for (Target target : targets) {
            Wire wire = seal("POST", target.gatewayPath(), QUERY);
            assertRoundTrip(target, wire, send(target.servletPath(), QUERY, wire.body(), wire));
        }
        verifyLogin(BffConstants.ENTRY_PLATFORM);
        verifyLogin(BffConstants.ENTRY_TENANT);
    }

    @Test
    void ciphertextSealedForTheOtherLoginDoesNotRunBusiness() throws Exception {
        for (Target target : targets) {
            Wire wire = seal("POST", target.otherGatewayPath(), QUERY);
            assertPlain(target, send(target.servletPath(), QUERY, wire.body(), wire),
                    CryptoErrorCode.CRYPTO_INTEGRITY_ERROR.getCode());
        }
        verifyNoInteractions(auth);
    }

    @Test
    void changedQueryDoesNotRunBusiness() throws Exception {
        for (Target target : targets) {
            Wire wire = seal("POST", target.gatewayPath(), QUERY);
            assertPlain(target, send(target.servletPath(), CHANGED_QUERY, wire.body(), wire),
                    CryptoErrorCode.CRYPTO_INTEGRITY_ERROR.getCode());
        }
        verifyNoInteractions(auth);
    }

    @Test
    void replayIsRejectedBeforeLoginRunsAgain() throws Exception {
        for (Target target : targets) {
            Wire wire = seal("POST", target.gatewayPath(), QUERY);
            assertRoundTrip(target, wire, send(target.servletPath(), QUERY, wire.body(), wire));
            assertPlain(target, send(target.servletPath(), QUERY, wire.body(), wire),
                    ReplayErrorCode.REPLAY_NONCE_DUPLICATE.getCode());
        }
        verifyLogin(BffConstants.ENTRY_PLATFORM);
        verifyLogin(BffConstants.ENTRY_TENANT);
    }

    @Test
    void tamperedBodyIsRejectedBeforeAuthAndDoesNotConsumeNonce() throws Exception {
        for (Target target : targets) {
            Wire wire = seal("POST", target.gatewayPath(), QUERY);
            byte[] broken = wire.body().clone();
            broken[broken.length - 1] ^= 1;
            assertPlain(target, send(target.servletPath(), QUERY, broken, wire),
                    CryptoErrorCode.CRYPTO_INTEGRITY_ERROR.getCode());
            assertRoundTrip(target, wire, send(target.servletPath(), QUERY, wire.body(), wire));
        }
        verifyLogin(BffConstants.ENTRY_PLATFORM);
        verifyLogin(BffConstants.ENTRY_TENANT);
    }

    private void verifyLogin(String entry) {
        verify(auth).login(eq(entry), argThat(body -> body != null
                && REQUEST_MARKER.equals(body.getPassword()) && "alice".equals(body.getUsername())), any(), any());
    }

    private MockMvc mvc(Map<String, HandlerMethod> methods, Object controller) throws Exception {
        InCryptoProperties properties = properties();
        ReplayProperties replay = new ReplayProperties();
        H2TransportFilter filter = new H2TransportFilter(properties,
                new H2KeyMaterial(new H2KeySetRegistry(properties, () -> System.currentTimeMillis() / 1000L)),
                new DefaultReplayGuard(replay, new MemoryNonceStore()), replay,
                request -> {
                    HandlerMethod method = methods.get(request.getRequestURI());
                    return method != null ? method : methods.get(request.getServletPath());
                });
        return MockMvcBuilders.standaloneSetup(controller)
                .addFilters(filter)
                .setMessageConverters(new MappingJackson2HttpMessageConverter())
                .setControllerAdvice(new GlobalExceptionHandlerResolver())
                .build();
    }

    private InCryptoProperties properties() throws Exception {
        keyPair = RSAUtil.generateKey();
        long now = System.currentTimeMillis() / 1000L;
        KeyPairGenerator roots = KeyPairGenerator.getInstance("EC");
        roots.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair root = roots.generateKeyPair();
        InCryptoProperties properties = new InCryptoProperties();
        properties.getHybrid().setActiveKid(KID);
        properties.getHybrid().setGatewayPrefix("");
        properties.getHybrid().getTrustedRoots().add(Base64.getEncoder().encodeToString(root.getPublic().getEncoded()));
        InCryptoProperties.KeyPair pair = new InCryptoProperties.KeyPair();
        pair.setSuite(SuiteId.RSA_AES256GCM.wireName());
        pair.setPublicKey(Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()));
        pair.setPrivateKey(Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded()));
        properties.getHybrid().getKeyPairs().put(KID, pair);
        String payload = "{\"version\":1,\"purpose\":\"transport-crypto\",\"audience\":\"shared\",\"generation\":1,"
                + "\"issuedAt\":" + (now - 60) + ",\"notBefore\":" + (now - 60) + ",\"expiresAt\":" + (now + 3600)
                + ",\"activeKid\":\"" + KID + "\",\"keys\":[{\"kid\":\"" + KID
                + "\",\"suite\":\"" + SuiteId.RSA_AES256GCM.wireName()
                + "\",\"keyFormat\":\"" + SuiteId.RSA_AES256GCM.keyFormat() + "\",\"publicKey\":\""
                + Base64Url.encode(keyPair.getPublic().getEncoded()) + "\",\"status\":\"active\"}]}";
        properties.getHybrid().setKeySet(CompactJws.sign(root.getPrivate(), payload.getBytes(StandardCharsets.UTF_8)));
        return properties;
    }

    private Wire seal(String method, String gatewayPath, String query) {
        byte[] plain = ("{\"transactionId\":\"tx-1\",\"username\":\"alice\",\"password\":\"" + REQUEST_MARKER + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        byte[] cek = new byte[32];
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(cek);
        new SecureRandom().nextBytes(nonce);
        String timestamp = Long.toString(System.currentTimeMillis());
        byte[] wrapped = RsaOaep.wrap(keyPair.getPublic(), cek, new SecureRandom());
        byte[] context = RequestContext.build(SuiteId.RSA_AES256GCM, KID, wrapped, nonce, timestamp,
                method, gatewayPath, query, "");
        byte[] body = ContentCrypto.sealRequest(SuiteId.RSA_AES256GCM, cek, KID, nonce, context, new byte[12], plain);
        return new Wire(body, cek, nonce, context, timestamp, Base64Url.encode(wrapped), Base64Url.encode(nonce));
    }

    private MvcResult send(String servletPath, String query, byte[] body, Wire wire) throws Exception {
        return mvc.perform(post(servletPath).contentType(RequestContext.CONTENT_TYPE)
                .header(H2RequestAuthenticator.HEADER_MODE, "h2")
                .header(H2RequestAuthenticator.HEADER_KID, KID)
                .header(H2RequestAuthenticator.HEADER_WRAPPED, wire.wrappedHeader())
                .header(H2RequestAuthenticator.HEADER_NONCE, wire.nonceHeader())
                .header(H2RequestAuthenticator.HEADER_TIMESTAMP, wire.timestamp())
                .content(body)
                .with(request -> {
                    request.setQueryString(query);
                    return request;
                })).andReturn();
    }

    private void assertRoundTrip(Target target, Wire wire, MvcResult result) {
        byte[] raw = result.getResponse().getContentAsByteArray();
        assertEquals(200, result.getResponse().getStatus(), target.name() + " " + latin1(raw));
        assertEquals("h2", result.getResponse().getHeader(H2RequestAuthenticator.HEADER_MODE), target.name());
        assertEquals(KID, result.getResponse().getHeader(H2RequestAuthenticator.HEADER_KID), target.name());
        assertNull(result.getResponse().getHeader(H2RequestAuthenticator.HEADER_NEXT), target.name());
        assertFalse(latin1(wire.body()).contains(REQUEST_MARKER), target.name());
        assertFalse(latin1(raw).contains(RESPONSE_MARKER), target.name());
        String opened = decrypt(result, wire);
        assertTrue(opened.contains(RESPONSE_MARKER), target.name() + " " + opened);
        assertTrue(opened.contains("\"success\":true"), target.name() + " " + opened);
    }

    private void assertPlain(Target target, MvcResult result, String code) {
        String body = latin1(result.getResponse().getContentAsByteArray());
        assertEquals(500, result.getResponse().getStatus(), target.name() + " " + body);
        assertNull(result.getResponse().getHeader(H2RequestAuthenticator.HEADER_MODE), target.name());
        assertTrue(body.contains(code), target.name() + " " + body);
        assertFalse(body.contains(REQUEST_MARKER), target.name());
    }

    private String decrypt(MvcResult result, Wire wire) {
        byte[] aad = RequestContext.responseAad(SuiteId.RSA_AES256GCM, wire.context(),
                result.getResponse().getStatus(), KID, "");
        byte[] plain = ContentCrypto.openResponse(SuiteId.RSA_AES256GCM, wire.cek(), KID, wire.nonce(), aad,
                result.getResponse().getContentAsByteArray());
        return new String(plain, StandardCharsets.UTF_8);
    }

    private static String latin1(byte[] bytes) {
        return new String(bytes, StandardCharsets.ISO_8859_1);
    }

    private static HandlerMethod handler(BffAuthAPI api, String name) {
        try {
            return new HandlerMethod(api, BffAuthAPI.class.getMethod(name, BffLoginDTO.class,
                    HttpServletRequest.class, HttpServletResponse.class));
        } catch (NoSuchMethodException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private record Target(String name, String servletPath, String entry, String otherGatewayPath) {
        private String gatewayPath() {
            return servletPath;
        }
    }

    private record Wire(byte[] body, byte[] cek, byte[] nonce, byte[] context, String timestamp,
                         String wrappedHeader, String nonceHeader) {
    }

    private static final class MemoryNonceStore implements NonceStore {
        private final Set<String> seen = new HashSet<>();

        @Override
        public boolean tryAcquire(String key, Duration ttl) {
            return seen.add(key);
        }
    }
}
