package com.ingot.framework.security.crypto.h2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.security.crypto.model.CryptoErrorCode;
import org.junit.jupiter.api.Test;

class H2RequestAuthenticatorTest {

    @Test
    void opensARequestOnlyAfterTheCiphertextMatchesThePath() {
        byte[] cek = new byte[32];
        cek[0] = 7;
        byte[] wrapped = new byte[256];
        wrapped[0] = 9;
        H2RequestAuthenticator authenticator = new H2RequestAuthenticator(new FixedKeys(cek), Duration.ofMinutes(5), 1024);
        byte[] nonce = new byte[16];
        nonce[0] = 3;
        byte[] context = RequestContext.build(SuiteId.RSA_AES256GCM, "k-vector", wrapped, nonce, "1700000000000",
                "POST", "/iam/v1/me/password", "a=1", "1");
        byte[] body = ContentCrypto.sealRequest(SuiteId.RSA_AES256GCM, cek, "k-vector", nonce, context,
                new byte[12], "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
        H2RequestAuthenticator.Opened opened = authenticator.open("POST", "/iam/v1/me/password", "a=1", "1",
                "h2", "k-vector", Base64Url.encode(wrapped), Base64Url.encode(nonce), "1700000000000",
                null, null, body, 1700000000000L);
        assertArrayEquals("{\"ok\":true}".getBytes(StandardCharsets.UTF_8), opened.plaintext());
        assertEquals(Duration.ofMinutes(10), authenticator.nonceTtl());
        BizException moved = assertThrows(BizException.class, () -> authenticator.open(
                "POST", "/iam/v1/platform/accounts", "a=1", "1",
                "h2", "k-vector", Base64Url.encode(wrapped), Base64Url.encode(nonce), "1700000000000",
                null, null, body, 1700000000000L));
        assertEquals(CryptoErrorCode.CRYPTO_INTEGRITY_ERROR.getCode(), moved.getCode());
    }

    @Test
    void rejectsH1AndAlgorithmHeadersBeforeUnwrap() {
        H2RequestAuthenticator authenticator = new H2RequestAuthenticator(new FixedKeys(new byte[32]), Duration.ofMinutes(5), 64);
        BizException h1 = assertThrows(BizException.class, () -> authenticator.open(
                "POST", "/iam/v1/me/password", "", "", "h1", "k-vector", "aa", "aa", "1700000000000",
                null, null, new byte[]{1}, 1700000000000L));
        assertEquals(CryptoErrorCode.CRYPTO_MALFORMED.getCode(), h1.getCode());
        BizException alg = assertThrows(BizException.class, () -> authenticator.open(
                "POST", "/iam/v1/me/password", "", "", "h2", "k-vector", "aa", "aa", "1700000000000",
                "RSA-OAEP-256", null, new byte[]{1}, 1700000000000L));
        assertEquals(CryptoErrorCode.CRYPTO_MALFORMED.getCode(), alg.getCode());
    }

    private static final class FixedKeys implements H2RequestAuthenticator.CekSource {
        private final byte[] cek;

        private FixedKeys(byte[] cek) {
            this.cek = cek;
        }

        @Override
        public SuiteId suiteOf(String kid) {
            return SuiteId.RSA_AES256GCM;
        }

        @Override
        public byte[] unwrap(String kid, byte[] wrappedKey) {
            return cek;
        }
    }
}
