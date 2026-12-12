package com.ingot.cloud.iam.interfaces.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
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

import com.ingot.cloud.iam.application.account.PlatformAccountService;
import com.ingot.cloud.iam.application.account.model.AccountCreateInput;
import com.ingot.cloud.iam.application.account.model.AccountSecret;
import com.ingot.cloud.iam.application.catalog.CatalogFacade;
import com.ingot.cloud.iam.application.catalog.model.ApplicationPurgeInput;
import com.ingot.cloud.iam.application.organization.MemberCommandService;
import com.ingot.cloud.iam.application.organization.MemberExportService;
import com.ingot.cloud.iam.application.organization.MemberFacade;
import com.ingot.cloud.iam.application.organization.MemberRejoin;
import com.ingot.cloud.iam.application.organization.MemberWorkbookService;
import com.ingot.cloud.iam.application.organization.OrganizationMemberQueryService;
import com.ingot.cloud.iam.application.organization.TenantMemberOnboarding;
import com.ingot.cloud.iam.application.organization.model.TenantMemberCreated;
import com.ingot.cloud.iam.application.shared.model.CreatedResource;
import com.ingot.cloud.iam.application.tenant.TenantQueryService;
import com.ingot.cloud.iam.application.tenant.model.OwnerTransferInput;
import com.ingot.cloud.iam.domain.organization.TenantMemberCreateInput;
import com.ingot.cloud.iam.domain.shared.VersionInput;
import com.ingot.cloud.iam.interfaces.http.platform.ApplicationPurgeRequest;
import com.ingot.cloud.iam.interfaces.http.platform.PlatformAccountAPI;
import com.ingot.cloud.iam.interfaces.http.platform.PlatformApplicationAPI;
import com.ingot.cloud.iam.interfaces.http.tenant.OwnerTransferRequest;
import com.ingot.cloud.iam.interfaces.http.tenant.TenantMemberCommandAPI;
import com.ingot.cloud.iam.interfaces.http.tenant.TenantSettingsAPI;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.method.HandlerMethod;

/**
 * 账号、清除应用、成员和所有者转交只接受本接口的 h2 密文。
 * 密文挪到另一个标记接口、查询串被改、重放或认证前损坏时，业务都不执行。
 */
class MarkedEndpointEncryptionTest {
    private static final String KID = "h2-endpoint";
    private static final String QUERY = "a=1";
    private static final String CHANGED_QUERY = "a=2";
    private static final String REQUEST_MARKER = "plain-secret-marker";
    private static final String RESPONSE_MARKER = "response-secret-marker";

    private KeyPair keyPair;
    private MockMvc mvc;
    private List<Target> targets;
    private PlatformAccountService accounts;
    private CatalogFacade catalog;
    private TenantMemberOnboarding onboarding;
    private TenantQueryService tenants;
    private Object[] unused;

    @BeforeEach
    void setup() throws Exception {
        accounts = mock(PlatformAccountService.class);
        catalog = mock(CatalogFacade.class);
        onboarding = mock(TenantMemberOnboarding.class);
        tenants = mock(TenantQueryService.class);
        var members = mock(MemberCommandService.class);
        var queries = mock(MemberFacade.class);
        var exports = mock(MemberExportService.class);
        var workbooks = mock(MemberWorkbookService.class);
        var rejoins = mock(MemberRejoin.class);
        var picker = mock(OrganizationMemberQueryService.class);
        unused = new Object[] {members, queries, exports, workbooks, rejoins, picker};
        when(accounts.create(any())).thenReturn(new AccountSecret(RESPONSE_MARKER));
        when(accounts.resetPassword(any(), any())).thenReturn(new AccountSecret(RESPONSE_MARKER));
        when(catalog.purgeApplication(any(), any())).thenReturn(new CreatedResource("app-1", RESPONSE_MARKER));
        when(onboarding.create(any())).thenReturn(new TenantMemberCreated("m-1", "v1", true, RESPONSE_MARKER));
        when(tenants.transferOwner(any())).thenReturn(new CreatedResource("owner-1", RESPONSE_MARKER));

        var accountApi = new PlatformAccountAPI(accounts);
        var applicationApi = new PlatformApplicationAPI(catalog);
        var memberApi = new TenantMemberCommandAPI(members, queries, exports, workbooks, onboarding, rejoins, picker);
        var settingsApi = new TenantSettingsAPI(tenants);
        Map<String, HandlerMethod> methods = Map.of(
                "/v1/platform/accounts", handler(accountApi, "create", AccountCreateInput.class),
                "/v1/platform/accounts/acct-1/reset-password",
                handler(accountApi, "resetPassword", String.class, VersionInput.class),
                "/v1/platform/applications/app-1/purge",
                handler(applicationApi, "purge", String.class, ApplicationPurgeRequest.class),
                "/v1/tenant/members", handler(memberApi, "create", TenantMemberCreateInput.class),
                "/v1/tenant/settings/owner-transfer", handler(settingsApi, "transfer", OwnerTransferRequest.class));
        mvc = mvc(methods, accountApi, applicationApi, memberApi, settingsApi);
        targets = List.of(
                new Target("创建账号", "POST", "/v1/platform/accounts", "/iam/v1/platform/accounts",
                        "POST", "/iam/v1/platform/accounts/acct-1/reset-password",
                        json("{\"username\":\"alice\",\"email\":\"" + REQUEST_MARKER + "@example.com\"}"),
                        () -> verify(accounts).create(argThat(input -> input != null
                                && "alice".equals(input.username())
                                && (REQUEST_MARKER + "@example.com").equals(input.email())))),
                new Target("重置口令", "POST", "/v1/platform/accounts/acct-1/reset-password",
                        "/iam/v1/platform/accounts/acct-1/reset-password",
                        "POST", "/iam/v1/platform/accounts",
                        json("{\"expectedVersion\":\"" + REQUEST_MARKER + "\"}"),
                        () -> verify(accounts).resetPassword(eq("acct-1"),
                                argThat(input -> input != null && REQUEST_MARKER.equals(input.expectedVersion())))),
                new Target("清除应用", "POST", "/v1/platform/applications/app-1/purge",
                        "/iam/v1/platform/applications/app-1/purge",
                        "POST", "/iam/v1/platform/accounts",
                        json("{\"expectedVersion\":\"9\",\"confirmation\":{\"kind\":\"LOGIN_PASSWORD\",\"secret\":\""
                                + REQUEST_MARKER + "\"}}"),
                        () -> verify(catalog).purgeApplication(eq("app-1"), argThat(this::purgeSecretMatches))),
                new Target("创建成员", "POST", "/v1/tenant/members", "/iam/v1/tenant/members",
                        "POST", "/iam/v1/tenant/settings/owner-transfer",
                        json("{\"displayName\":\"张三\",\"phone\":\"13800138000\",\"email\":\""
                                + REQUEST_MARKER + "@example.com\",\"departments\":[{\"id\":\"dept-1\",\"primary\":true}]}"),
                        () -> verify(onboarding).create(argThat(input -> input != null
                                && "13800138000".equals(input.phone())
                                && (REQUEST_MARKER + "@example.com").equals(input.email())))),
                new Target("转移所有者", "POST", "/v1/tenant/settings/owner-transfer",
                        "/iam/v1/tenant/settings/owner-transfer",
                        "POST", "/iam/v1/tenant/members",
                        json("{\"expectedVersion\":\"9\",\"newOwnerMemberId\":\"member-9\",\"confirmation\":"
                                + "{\"kind\":\"LOGIN_PASSWORD\",\"secret\":\"" + REQUEST_MARKER + "\"}}"),
                        () -> verify(tenants).transferOwner(argThat(this::ownerSecretMatches))));
    }

    @Test
    void wholeMessageRoundTripsAndKeepsPlaintextOffTheWire() throws Exception {
        for (Target target : targets) {
            Wire wire = seal(target.method(), target.gatewayPath(), QUERY, target.plain());
            assertRoundTrip(target, wire, send(target.method(), target.servletPath(), QUERY, wire.body(), wire));
        }
        for (Target target : targets) {
            target.verifyOnce().run();
        }
        verifyNoInteractions(unused);
    }

    @Test
    void ciphertextSealedForAnotherMarkedEndpointDoesNotRunBusiness() throws Exception {
        for (Target target : targets) {
            Wire wire = seal(target.otherMethod(), target.otherGatewayPath(), QUERY, target.plain());
            assertPlain(target, send(target.method(), target.servletPath(), QUERY, wire.body(), wire),
                    CryptoErrorCode.CRYPTO_INTEGRITY_ERROR.getCode());
        }
        verifyNoInteractions(accounts, catalog, onboarding, tenants);
        verifyNoInteractions(unused);
    }

    @Test
    void changedQueryDoesNotRunBusiness() throws Exception {
        for (Target target : targets) {
            Wire wire = seal(target.method(), target.gatewayPath(), QUERY, target.plain());
            assertPlain(target, send(target.method(), target.servletPath(), CHANGED_QUERY, wire.body(), wire),
                    CryptoErrorCode.CRYPTO_INTEGRITY_ERROR.getCode());
        }
        verifyNoInteractions(accounts, catalog, onboarding, tenants);
        verifyNoInteractions(unused);
    }

    @Test
    void replayIsRejectedBeforeBusinessRunsAgain() throws Exception {
        for (Target target : targets) {
            Wire wire = seal(target.method(), target.gatewayPath(), QUERY, target.plain());
            assertRoundTrip(target, wire, send(target.method(), target.servletPath(), QUERY, wire.body(), wire));
            assertPlain(target, send(target.method(), target.servletPath(), QUERY, wire.body(), wire),
                    ReplayErrorCode.REPLAY_NONCE_DUPLICATE.getCode());
        }
        for (Target target : targets) {
            target.verifyOnce().run();
        }
    }

    @Test
    void tamperedBodyIsRejectedBeforeAuthAndDoesNotConsumeNonce() throws Exception {
        for (Target target : targets) {
            Wire wire = seal(target.method(), target.gatewayPath(), QUERY, target.plain());
            byte[] broken = wire.body().clone();
            broken[broken.length - 1] ^= 1;
            assertPlain(target, send(target.method(), target.servletPath(), QUERY, broken, wire),
                    CryptoErrorCode.CRYPTO_INTEGRITY_ERROR.getCode());
            assertRoundTrip(target, wire, send(target.method(), target.servletPath(), QUERY, wire.body(), wire));
        }
        for (Target target : targets) {
            target.verifyOnce().run();
        }
    }

    private boolean purgeSecretMatches(ApplicationPurgeInput input) {
        return input != null && input.confirmation() != null && REQUEST_MARKER.equals(input.confirmation().secret());
    }

    private boolean ownerSecretMatches(OwnerTransferInput input) {
        return input != null && "member-9".equals(input.newOwnerMemberId())
                && input.confirmation() != null && REQUEST_MARKER.equals(input.confirmation().secret());
    }

    private MockMvc mvc(Map<String, HandlerMethod> methods, Object... controllers) throws Exception {
        InCryptoProperties properties = properties("/iam");
        ReplayProperties replay = new ReplayProperties();
        H2TransportFilter filter = new H2TransportFilter(properties,
                new H2KeyMaterial(new H2KeySetRegistry(properties, () -> System.currentTimeMillis() / 1000L)),
                new DefaultReplayGuard(replay, new MemoryNonceStore()), replay,
                request -> {
                    HandlerMethod method = methods.get(request.getRequestURI());
                    return method != null ? method : methods.get(request.getServletPath());
                });
        return MockMvcBuilders.standaloneSetup(controllers)
                .addFilters(filter)
                .setMessageConverters(new MappingJackson2HttpMessageConverter())
                .setControllerAdvice(new GlobalExceptionHandlerResolver())
                .build();
    }

    private InCryptoProperties properties(String gatewayPrefix) throws Exception {
        keyPair = RSAUtil.generateKey();
        long now = System.currentTimeMillis() / 1000L;
        KeyPairGenerator roots = KeyPairGenerator.getInstance("EC");
        roots.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair root = roots.generateKeyPair();
        InCryptoProperties properties = new InCryptoProperties();
        properties.getHybrid().setActiveKid(KID);
        properties.getHybrid().setGatewayPrefix(gatewayPrefix);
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

    private Wire seal(String method, String gatewayPath, String query, byte[] plain) {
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

    private MvcResult send(String method, String servletPath, String query, byte[] body, Wire wire) throws Exception {
        if (!"POST".equals(method)) {
            throw new IllegalStateException(method);
        }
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
        assertEquals(RequestContext.CONTENT_TYPE, result.getResponse().getContentType(), target.name());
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
        assertFalse(body.contains(RESPONSE_MARKER), target.name());
    }

    private String decrypt(MvcResult result, Wire wire) {
        byte[] aad = RequestContext.responseAad(SuiteId.RSA_AES256GCM, wire.context(),
                result.getResponse().getStatus(), KID, "");
        byte[] plain = ContentCrypto.openResponse(SuiteId.RSA_AES256GCM, wire.cek(), KID, wire.nonce(), aad,
                result.getResponse().getContentAsByteArray());
        return new String(plain, StandardCharsets.UTF_8);
    }

    private static byte[] json(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String latin1(byte[] bytes) {
        return new String(bytes, StandardCharsets.ISO_8859_1);
    }

    private static HandlerMethod handler(Object bean, String name, Class<?>... parameters) {
        try {
            return new HandlerMethod(bean, bean.getClass().getMethod(name, parameters));
        } catch (NoSuchMethodException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private record Target(String name, String method, String servletPath, String gatewayPath, String otherMethod,
                           String otherGatewayPath, byte[] plain, Runnable verifyOnce) {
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
