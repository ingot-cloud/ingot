package com.ingot.cloud.iam.interfaces.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.iam.application.account.CurrentAccountService;
import com.ingot.cloud.iam.application.account.model.CurrentPasswordInput;
import com.ingot.cloud.iam.application.authorization.IamAccess;
import com.ingot.cloud.iam.application.session.SessionService;
import com.ingot.cloud.iam.domain.identity.ActiveIdentity;
import com.ingot.cloud.iam.infrastructure.persistence.AccountQueryRepository;
import com.ingot.cloud.iam.infrastructure.persistence.AccountWriteRepository;
import com.ingot.cloud.iam.infrastructure.persistence.SessionRepository;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamAccountEntity;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.status.BaseErrorCode;
import com.ingot.framework.commons.utils.crypto.RSAUtil;
import com.ingot.framework.core.error.GlobalExceptionHandlerResolver;
import com.ingot.framework.security.account.domain.port.inbound.ChangePasswordUseCase;
import com.ingot.framework.security.credential.model.CredentialErrorCode;
import com.ingot.framework.security.credential.model.PolicyCheckContext;
import com.ingot.framework.security.credential.policy.PasswordStrengthPolicy;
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
import com.ingot.framework.security.replay.ReplayProperties;
import com.ingot.framework.security.replay.store.NonceStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.method.HandlerMethod;

/**
 * 当前口令接口只接受 h2 整体加密。认证前失败保持明文，认证后的业务结果整包加密。
 */
class CurrentPasswordEncryptionTest {
    private static final String PATH = "/v1/me/password";
    private static final String GATEWAY_PATH = "/iam/v1/me/password";
    private static final String KID = "password-test";
    private static final String PASSWORD = "test-new-password";
    private static final String OLD_PASSWORD = "test-old-password";
    private final ObjectMapper mapper = new ObjectMapper();
    private final ChangePasswordUseCase passwords = mock(ChangePasswordUseCase.class);
    private final SessionService sessions = mock(SessionService.class);
    private final IamAccountEntity account = new IamAccountEntity();
    private KeyPair keyPair;
    private MockMvc mvc;
    private byte[] lastCek;
    private byte[] lastNonce;
    private byte[] lastContext;

    @BeforeEach
    void setup() throws Exception {
        keyPair = RSAUtil.generateKey();
        long now = System.currentTimeMillis() / 1000L;
        KeyPairGenerator roots = KeyPairGenerator.getInstance("EC");
        roots.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair root = roots.generateKeyPair();
        InCryptoProperties properties = new InCryptoProperties();
        properties.getHybrid().setActiveKid(KID);
        properties.getHybrid().setGatewayPrefix("/iam");
        properties.getHybrid().getTrustedRoots().add(Base64.getEncoder().encodeToString(root.getPublic().getEncoded()));
        InCryptoProperties.KeyPair pair = new InCryptoProperties.KeyPair();
        pair.setSuite(SuiteId.RSA_AES256GCM.wireName());
        pair.setPublicKey(Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()));
        pair.setPrivateKey(Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded()));
        properties.getHybrid().getKeyPairs().put(KID, pair);
        String payload = "{\"version\":1,\"purpose\":\"transport-crypto\",\"audience\":\"shared\",\"generation\":1,"
                + "\"issuedAt\":" + (now - 60) + ",\"notBefore\":" + (now - 60) + ",\"expiresAt\":" + (now + 3600)
                + ",\"activeKid\":\"" + KID + "\",\"keys\":[{\"kid\":\"" + KID
                + "\",\"suite\":\"RSA_AES256GCM\",\"keyFormat\":\"SPKI_DER\",\"publicKey\":\""
                + Base64Url.encode(keyPair.getPublic().getEncoded()) + "\",\"status\":\"active\"}]}";
        properties.getHybrid().setKeySet(CompactJws.sign(root.getPrivate(), payload.getBytes(StandardCharsets.UTF_8)));
        ReplayProperties replay = new ReplayProperties();
        H2TransportFilter filter = new H2TransportFilter(properties,
                new H2KeyMaterial(new H2KeySetRegistry(properties, () -> now)),
                new DefaultReplayGuard(replay, new MemoryNonceStore()), replay,
                request -> {
                    try {
                        return new HandlerMethod(new CurrentSessionAPI(sessions, null),
                                CurrentSessionAPI.class.getMethod("updatePassword",
                                        com.ingot.cloud.iam.application.account.model.CurrentPasswordInput.class));
                    } catch (NoSuchMethodException ex) {
                        throw new IllegalStateException(ex);
                    }
                });
        var access = mock(IamAccess.class);
        var queries = mock(AccountQueryRepository.class);
        var context = new AuthorizationContext(AuthorizationDomain.PLATFORM, null, "1", "2");
        when(access.requireCurrent()).thenReturn(new ActiveIdentity(context, "0", "0", null));
        account.setId(BigInteger.ONE);
        account.setMustChangePassword(true);
        when(queries.find(1L)).thenReturn(account);
        var service = new CurrentAccountService(access, queries, mock(AccountWriteRepository.class),
                mock(SessionRepository.class), passwords);
        mvc = MockMvcBuilders.standaloneSetup(new CurrentSessionAPI(sessions, service))
                .addFilters(filter)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .setControllerAdvice(new IamErrorHandler(), new GlobalExceptionHandlerResolver())
                .build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void wholeEncryptedPayloadReachesCorrectPasswordUseCase(boolean forced) throws Exception {
        account.setMustChangePassword(forced);
        var input = new CurrentPasswordInput(forced ? null : OLD_PASSWORD, PASSWORD, PASSWORD);
        MvcResult result = mvc.perform(encryptedRequest(input, false)).andReturn();
        assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        String body = decrypt(result);
        assertTrue(body.contains("\"success\":true"));
        if (forced) {
            verify(passwords).forceChangePassword(argThat(command ->
                    command.getUserId().equals(1L) && PASSWORD.equals(command.getNewPassword())));
            verify(passwords, never()).changePassword(any());
        } else {
            verify(passwords).changePassword(argThat(command -> command.getUserId().equals(1L)
                    && OLD_PASSWORD.equals(command.getOldPassword()) && PASSWORD.equals(command.getNewPassword())
                    && PASSWORD.equals(command.getConfirmPassword())));
            verify(passwords, never()).forceChangePassword(any());
        }
        verifyNoInteractions(sessions);
    }

    @Test
    void decryptedBlankPasswordsStillFailValidation() throws Exception {
        MvcResult result = mvc.perform(encryptedRequest(new CurrentPasswordInput(null, "", ""), false))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertTrue(decrypt(result).contains(BaseErrorCode.ILLEGAL_REQUEST_PARAMS.getCode()));
        verifyNoInteractions(passwords);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void overlongPasswordReturnsConfiguredLimitAndCanBeCorrected(boolean forced) throws Exception {
        account.setMustChangePassword(forced);
        var policy = new PasswordStrengthPolicy();
        policy.setMaxLength(20);
        if (forced) {
            doAnswer(call -> {
                var command = call.getArgument(0, ChangePasswordUseCase.ForceChangePasswordCommand.class);
                return policy.check(PolicyCheckContext.builder().password(command.getNewPassword()).build()).ifErrorThrow();
            }).when(passwords).forceChangePassword(any());
        } else {
            doAnswer(call -> {
                var command = call.getArgument(0, ChangePasswordUseCase.ChangePasswordCommand.class);
                return policy.check(PolicyCheckContext.builder().password(command.getNewPassword()).build()).ifErrorThrow();
            }).when(passwords).changePassword(any());
        }
        String atLimit = "Aa7!".repeat(5);
        String overLimit = atLimit + "x";
        String oldPassword = forced ? null : OLD_PASSWORD;
        MvcResult rejected = mvc.perform(encryptedRequest(new CurrentPasswordInput(oldPassword, overLimit, overLimit), false))
                .andExpect(status().isBadRequest()).andReturn();
        String rejectedBody = decrypt(rejected);
        assertTrue(rejectedBody.contains(CredentialErrorCode.STRENGTH.getCode()));
        assertTrue(rejectedBody.contains("密码长度过长，最多20个字符"));
        String accepted = decrypt(mvc.perform(encryptedRequest(new CurrentPasswordInput(oldPassword, atLimit, atLimit), false))
                .andExpect(status().isOk()).andReturn());
        assertTrue(accepted.contains("\"success\":true"));
    }

    @Test
    void plaintextWithoutProtocolHeadersCannotChangePassword() throws Exception {
        String body = mvc.perform(put(PATH).contentType("application/json")
                        .content(mapper.writeValueAsBytes(new CurrentPasswordInput(null, PASSWORD, PASSWORD))))
                .andExpect(status().isInternalServerError())
                .andReturn().getResponse().getContentAsString();
        assertTrue(body.contains(CryptoErrorCode.CRYPTO_MALFORMED.getCode()));
        verifyNoInteractions(passwords);
    }

    @Test
    void tamperedCiphertextFailsBeforePasswordUseCase() throws Exception {
        String body = mvc.perform(encryptedRequest(new CurrentPasswordInput(null, PASSWORD, PASSWORD), true))
                .andExpect(status().isInternalServerError())
                .andReturn().getResponse().getContentAsString();
        assertTrue(body.contains(CryptoErrorCode.CRYPTO_INTEGRITY_ERROR.getCode()));
        verifyNoInteractions(passwords);
    }

    private MockHttpServletRequestBuilder encryptedRequest(CurrentPasswordInput input, boolean tamper) throws Exception {
        lastCek = new byte[32];
        new SecureRandom().nextBytes(lastCek);
        lastNonce = new byte[16];
        new SecureRandom().nextBytes(lastNonce);
        String timestamp = Long.toString(System.currentTimeMillis());
        byte[] wrapped = RsaOaep.wrap(keyPair.getPublic(), lastCek, new SecureRandom());
        byte[] plain = mapper.writeValueAsBytes(input);
        lastContext = RequestContext.build(SuiteId.RSA_AES256GCM, KID, wrapped, lastNonce, timestamp,
                "PUT", GATEWAY_PATH, "", "");
        byte[] wire = ContentCrypto.sealRequest(SuiteId.RSA_AES256GCM, lastCek, KID, lastNonce, lastContext,
                new byte[12], plain);
        if (tamper) {
            wire[wire.length - 1] ^= 1;
        }
        return put(PATH).contentType(RequestContext.CONTENT_TYPE)
                .header(H2RequestAuthenticator.HEADER_MODE, "h2")
                .header(H2RequestAuthenticator.HEADER_KID, KID)
                .header(H2RequestAuthenticator.HEADER_WRAPPED, Base64Url.encode(wrapped))
                .header(H2RequestAuthenticator.HEADER_NONCE, Base64Url.encode(lastNonce))
                .header(H2RequestAuthenticator.HEADER_TIMESTAMP, timestamp)
                .content(wire);
    }

    private String decrypt(MvcResult result) {
        int status = result.getResponse().getStatus();
        byte[] aad = RequestContext.responseAad(SuiteId.RSA_AES256GCM, lastContext, status, KID, "");
        byte[] plain = ContentCrypto.openResponse(SuiteId.RSA_AES256GCM, lastCek, KID, lastNonce, aad,
                result.getResponse().getContentAsByteArray());
        return new String(plain, StandardCharsets.UTF_8);
    }

    private static final class MemoryNonceStore implements NonceStore {
        private final Set<String> seen = new HashSet<>();

        @Override
        public boolean tryAcquire(String key, Duration ttl) {
            return seen.add(key);
        }
    }
}
