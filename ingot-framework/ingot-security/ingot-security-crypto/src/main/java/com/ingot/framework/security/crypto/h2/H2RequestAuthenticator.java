package com.ingot.framework.security.crypto.h2;

import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.security.crypto.model.CryptoErrorCode;
import com.ingot.framework.security.crypto.utils.CryptoUtils;

/**
 * 标记请求在进入业务之前的校验。顺序是格式、时间窗、解包、解密，然后才允许占用 nonce。
 */
public final class H2RequestAuthenticator {

    public static final String HEADER_MODE = "In-Crypto-Md";
    public static final String HEADER_KID = "In-Crypto-Kv";
    public static final String HEADER_WRAPPED = "In-Crypto-Sk";
    public static final String HEADER_NONCE = "In-Crypto-No";
    public static final String HEADER_TIMESTAMP = "In-Crypto-Ts";
    public static final String HEADER_ALG = "In-Crypto-Al";
    public static final String HEADER_ENC = "In-Crypto-En";
    /** GET 的空明文信封，携带 IV 与认证标签。 */
    public static final String HEADER_TAG = "In-Crypto-Tag";
    public static final String HEADER_NEXT = "In-Crypto-Nh";
    public static final int HARD_BODY_LIMIT = 1024 * 1024;

    private final CekSource keys;
    private final Duration clockSkew;
    private final int maxBodyBytes;

    public H2RequestAuthenticator(CekSource keys, Duration clockSkew, int maxBodyBytes) {
        this.keys = keys;
        this.clockSkew = clockSkew == null ? Duration.ofMinutes(5) : clockSkew;
        int requested = maxBodyBytes <= 0 ? HARD_BODY_LIMIT : maxBodyBytes;
        this.maxBodyBytes = Math.min(requested, HARD_BODY_LIMIT);
    }

    public Opened open(String method, String gatewayPath, String rawQuery, String bffVersion,
                        String mode, String kid, String wrappedHeader, String nonceHeader, String timestamp,
                        String algorithmHeader, String encodingHeader, byte[] body, long nowMillis) {
        if (algorithmHeader != null || encodingHeader != null) {
            CryptoUtils.throwError(CryptoErrorCode.CRYPTO_MALFORMED);
        }
        if (isBlank(mode) || isBlank(kid) || isBlank(wrappedHeader) || isBlank(nonceHeader) || isBlank(timestamp)) {
            CryptoUtils.throwError(CryptoErrorCode.CRYPTO_HEADER_MISSING);
        }
        if (!"h2".equals(mode)) {
            CryptoUtils.throwError(CryptoErrorCode.CRYPTO_MALFORMED);
        }
        if (!kid.matches("[A-Za-z0-9._-]{1,64}")) {
            CryptoUtils.throwError(CryptoErrorCode.CRYPTO_MALFORMED);
        }
        if (body == null || body.length > maxBodyBytes) {
            CryptoUtils.throwError(CryptoErrorCode.CRYPTO_MALFORMED);
        }
        byte[] wrapped = decode(wrappedHeader);
        byte[] nonce = decode(nonceHeader);
        if (nonce.length != 16) {
            CryptoUtils.throwError(CryptoErrorCode.CRYPTO_MALFORMED);
        }
        long ts = parseTimestamp(timestamp);
        long skew = clockSkew.toMillis();
        if (Math.abs(nowMillis - ts) > skew) {
            CryptoUtils.throwError(CryptoErrorCode.CRYPTO_TIMESTAMP);
        }
        SuiteId suite;
        byte[] cek;
        try {
            suite = keys.suiteOf(kid);
            if (wrapped.length != suite.wrappedKeyLength()) {
                CryptoUtils.throwError(CryptoErrorCode.CRYPTO_KEY_UNWRAP_ERROR);
            }
            cek = keys.unwrap(kid, wrapped);
        } catch (H2Exception ex) {
            throw mapped(ex);
        }
        if (cek.length != suite.contentKeyLength()) {
            CryptoUtils.throwError(CryptoErrorCode.CRYPTO_KEY_UNWRAP_ERROR);
        }
        byte[] context = RequestContext.build(suite, kid, wrapped, nonce, timestamp, method, gatewayPath,
                rawQuery == null ? "" : rawQuery, bffVersion == null ? "" : bffVersion);
        final byte[] plaintext;
        try {
            plaintext = ContentCrypto.openRequest(suite, cek, kid, nonce, context, body);
        } catch (H2Exception ex) {
            throw mapped(ex);
        }
        if (plaintext.length > 0 && !isJson(plaintext)) {
            CryptoUtils.throwError(CryptoErrorCode.CRYPTO_MALFORMED);
        }
        return new Opened(suite, kid, nonce, cek, context, plaintext);
    }

    public Duration nonceTtl() {
        return clockSkew.multipliedBy(2);
    }

    public int maxBodyBytes() {
        return maxBodyBytes;
    }

    private static BizException mapped(H2Exception ex) {
        CryptoErrorCode code = switch (ex.kind()) {
            case UNWRAP -> CryptoErrorCode.CRYPTO_KEY_UNWRAP_ERROR;
            case INTEGRITY -> CryptoErrorCode.CRYPTO_INTEGRITY_ERROR;
            case MALFORMED -> CryptoErrorCode.CRYPTO_MALFORMED;
        };
        return new BizException(code);
    }

    private static byte[] decode(String value) {
        try {
            return Base64Url.decode(value);
        } catch (H2Exception ex) {
            throw mapped(ex);
        }
    }

    private static long parseTimestamp(String timestamp) {
        if (timestamp.length() < 1 || timestamp.length() > 13 || timestamp.charAt(0) == '0') {
            CryptoUtils.throwError(CryptoErrorCode.CRYPTO_MALFORMED);
        }
        for (int i = 0; i < timestamp.length(); i++) {
            char c = timestamp.charAt(i);
            if (c < '0' || c > '9') {
                CryptoUtils.throwError(CryptoErrorCode.CRYPTO_MALFORMED);
            }
        }
        try {
            return Long.parseLong(timestamp);
        } catch (NumberFormatException ex) {
            CryptoUtils.throwError(CryptoErrorCode.CRYPTO_MALFORMED);
            return 0;
        }
    }

    private static boolean isJson(byte[] plaintext) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(plaintext))
                    .toString();
            if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
                return false;
            }
            JsonFactory factory = new JsonFactory();
            try (JsonParser parser = factory.createParser(text)) {
                JsonToken token = parser.nextToken();
                if (token == null) {
                    return false;
                }
                parser.skipChildren();
                return parser.nextToken() == null;
            }
        } catch (java.io.IOException | RuntimeException ex) {
            return false;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    public record Opened(SuiteId suite, String kid, byte[] nonce, byte[] cek, byte[] requestContext, byte[] plaintext) {
    }

    public interface CekSource {
        SuiteId suiteOf(String kid);

        byte[] unwrap(String kid, byte[] wrappedKey);
    }
}
