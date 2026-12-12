package com.ingot.cloud.member.web.v1.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.ingot.cloud.member.api.model.dto.user.MemberUserInfoDTO;
import com.ingot.cloud.member.asset.MemberImageAccess;
import com.ingot.cloud.member.service.biz.BizAuthService;
import com.ingot.cloud.member.service.biz.BizUserService;
import com.ingot.framework.commons.utils.crypto.RSAUtil;
import com.ingot.framework.core.error.GlobalExceptionHandlerResolver;
import com.ingot.framework.security.core.userdetails.InUser;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.method.HandlerMethod;

/**
 * 成员当前用户 GET 的响应只出现在 h2 密文里。
 * 从其他标记接口搬来的密文、被改过的查询串、重放和认证前损坏都不读取用户。
 */
class AppUserEncryptionTest {
    private static final String KID = "h2-endpoint";
    private static final String PATH = "/v1/app/user";
    private static final String GATEWAY_PATH = "/member/v1/app/user";
    private static final String OTHER_GATEWAY_PATH = "/iam/v1/me/password";
    private static final String QUERY = "a=1";
    private static final String CHANGED_QUERY = "a=2";
    private static final String RESPONSE_MARKER = "response-secret-marker";

    private KeyPair keyPair;
    private MockMvc mvc;
    private MemberImageAccess images;
    private BizAuthService auth;
    private BizUserService users;

    @BeforeEach
    void setup() throws Exception {
        images = mock(MemberImageAccess.class);
        auth = mock(BizAuthService.class);
        users = mock(BizUserService.class);
        when(images.requireAppUser()).thenReturn(7L);
        MemberUserInfoDTO info = new MemberUserInfoDTO();
        info.setRoles(List.of(RESPONSE_MARKER));
        when(auth.getUserInfo(nullable(InUser.class))).thenReturn(info);
        AppUserAPI api = new AppUserAPI(images, auth, users);
        HandlerMethod marked = new HandlerMethod(api, AppUserAPI.class.getMethod("user"));
        InCryptoProperties properties = properties();
        ReplayProperties replay = new ReplayProperties();
        H2TransportFilter filter = new H2TransportFilter(properties,
                new H2KeyMaterial(new H2KeySetRegistry(properties, () -> System.currentTimeMillis() / 1000L)),
                new DefaultReplayGuard(replay, new MemoryNonceStore()), replay,
                request -> PATH.equals(request.getRequestURI()) || PATH.equals(request.getServletPath()) ? marked : null);
        mvc = MockMvcBuilders.standaloneSetup(api)
                .addFilters(filter)
                .setMessageConverters(new MappingJackson2HttpMessageConverter())
                .setControllerAdvice(new GlobalExceptionHandlerResolver())
                .build();
    }

    @Test
    void wholeResponseRoundTripsAndKeepsRolesOffTheWire() throws Exception {
        Wire wire = seal("GET", GATEWAY_PATH, QUERY);
        assertRoundTrip(wire, send(QUERY, wire.body(), wire));
        verify(images).requireAppUser();
        verify(auth).getUserInfo(nullable(InUser.class));
        verifyNoInteractions(users);
    }

    @Test
    void ciphertextSealedForAnotherMarkedEndpointDoesNotRunBusiness() throws Exception {
        Wire wire = seal("PUT", OTHER_GATEWAY_PATH, QUERY);
        assertPlain(send(QUERY, wire.body(), wire), CryptoErrorCode.CRYPTO_INTEGRITY_ERROR.getCode());
        verifyNoInteractions(images, auth, users);
    }

    @Test
    void changedQueryDoesNotRunBusiness() throws Exception {
        Wire wire = seal("GET", GATEWAY_PATH, QUERY);
        assertPlain(send(CHANGED_QUERY, wire.body(), wire), CryptoErrorCode.CRYPTO_INTEGRITY_ERROR.getCode());
        verifyNoInteractions(images, auth, users);
    }

    @Test
    void replayIsRejectedBeforeUserIsReadAgain() throws Exception {
        Wire wire = seal("GET", GATEWAY_PATH, QUERY);
        assertRoundTrip(wire, send(QUERY, wire.body(), wire));
        assertPlain(send(QUERY, wire.body(), wire), ReplayErrorCode.REPLAY_NONCE_DUPLICATE.getCode());
        verify(images).requireAppUser();
        verify(auth).getUserInfo(nullable(InUser.class));
    }

    @Test
    void tamperedBodyIsRejectedBeforeAuthAndDoesNotConsumeNonce() throws Exception {
        Wire wire = seal("GET", GATEWAY_PATH, QUERY);
        byte[] broken = wire.body().clone();
        broken[broken.length - 1] ^= 1;
        assertPlain(send(QUERY, broken, wire), CryptoErrorCode.CRYPTO_INTEGRITY_ERROR.getCode());
        assertRoundTrip(wire, send(QUERY, wire.body(), wire));
        verify(images).requireAppUser();
        verify(auth).getUserInfo(nullable(InUser.class));
    }

    private InCryptoProperties properties() throws Exception {
        keyPair = RSAUtil.generateKey();
        long now = System.currentTimeMillis() / 1000L;
        KeyPairGenerator roots = KeyPairGenerator.getInstance("EC");
        roots.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair root = roots.generateKeyPair();
        InCryptoProperties properties = new InCryptoProperties();
        properties.getHybrid().setActiveKid(KID);
        properties.getHybrid().setGatewayPrefix("/member");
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
        byte[] cek = new byte[32];
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(cek);
        new SecureRandom().nextBytes(nonce);
        String timestamp = Long.toString(System.currentTimeMillis());
        byte[] wrapped = RsaOaep.wrap(keyPair.getPublic(), cek, new SecureRandom());
        byte[] context = RequestContext.build(SuiteId.RSA_AES256GCM, KID, wrapped, nonce, timestamp,
                method, gatewayPath, query, "");
        byte[] body = ContentCrypto.sealRequest(SuiteId.RSA_AES256GCM, cek, KID, nonce, context, new byte[12], new byte[0]);
        return new Wire(body, cek, nonce, context, timestamp, Base64Url.encode(wrapped), Base64Url.encode(nonce));
    }

    private MvcResult send(String query, byte[] body, Wire wire) throws Exception {
        return mvc.perform(get(PATH)
                .header(H2RequestAuthenticator.HEADER_MODE, "h2")
                .header(H2RequestAuthenticator.HEADER_KID, KID)
                .header(H2RequestAuthenticator.HEADER_WRAPPED, wire.wrappedHeader())
                .header(H2RequestAuthenticator.HEADER_NONCE, wire.nonceHeader())
                .header(H2RequestAuthenticator.HEADER_TIMESTAMP, wire.timestamp())
                .header(H2RequestAuthenticator.HEADER_TAG, Base64Url.encode(body))
                .with(request -> {
                    request.setQueryString(query);
                    return request;
                })).andReturn();
    }

    private void assertRoundTrip(Wire wire, MvcResult result) {
        byte[] raw = result.getResponse().getContentAsByteArray();
        assertEquals(200, result.getResponse().getStatus(), latin1(raw));
        assertEquals("h2", result.getResponse().getHeader(H2RequestAuthenticator.HEADER_MODE));
        assertEquals(KID, result.getResponse().getHeader(H2RequestAuthenticator.HEADER_KID));
        assertNull(result.getResponse().getHeader(H2RequestAuthenticator.HEADER_NEXT));
        assertFalse(latin1(raw).contains(RESPONSE_MARKER));
        String opened = decrypt(result, wire);
        assertTrue(opened.contains(RESPONSE_MARKER), opened);
        assertTrue(opened.contains("\"success\":true"), opened);
    }

    private void assertPlain(MvcResult result, String code) {
        String body = latin1(result.getResponse().getContentAsByteArray());
        assertEquals(500, result.getResponse().getStatus(), body);
        assertNull(result.getResponse().getHeader(H2RequestAuthenticator.HEADER_MODE));
        assertTrue(body.contains(code), body);
        assertFalse(body.contains(RESPONSE_MARKER));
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
