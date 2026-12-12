package com.ingot.framework.security.crypto.h2;

/**
 * 用已经解包的 CEK 加密或解密一次请求或响应。
 */
public final class ContentCrypto {

    private ContentCrypto() {
    }

    public static byte[] requestKey(SuiteId suite, byte[] cek, String kid, byte[] nonce) {
        return Hkdf.derive(suite, cek, kid, nonce, "req");
    }

    public static byte[] responseKey(SuiteId suite, byte[] cek, String kid, byte[] nonce) {
        return Hkdf.derive(suite, cek, kid, nonce, "resp");
    }

    public static byte[] sealRequest(SuiteId suite, byte[] cek, String kid, byte[] nonce, byte[] requestContext,
                                      byte[] iv, byte[] plaintext) {
        return AeadCipher.seal(suite, requestKey(suite, cek, kid, nonce), iv, requestContext, plaintext);
    }

    public static byte[] openRequest(SuiteId suite, byte[] cek, String kid, byte[] nonce, byte[] requestContext,
                                      byte[] wire) {
        return AeadCipher.open(suite, requestKey(suite, cek, kid, nonce), requestContext, wire);
    }

    public static byte[] sealResponse(SuiteId suite, byte[] cek, String kid, byte[] nonce, byte[] responseAad,
                                       byte[] iv, byte[] plaintext) {
        return AeadCipher.seal(suite, responseKey(suite, cek, kid, nonce), iv, responseAad, plaintext);
    }

    public static byte[] openResponse(SuiteId suite, byte[] cek, String kid, byte[] nonce, byte[] responseAad,
                                       byte[] wire) {
        return AeadCipher.open(suite, responseKey(suite, cek, kid, nonce), responseAad, wire);
    }
}
