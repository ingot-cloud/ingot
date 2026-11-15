package com.ingot.framework.commons.utils;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * <p>认证内部服务调用者并绑定请求语义；重放仍读取当前账本，写操作必须按操作ID/代次幂等。</p>
 * @author jy
 * @since 1.0.0
 */
public final class SessionAuthoritySignature {
    private static final String HMAC = "HmacSHA256";
    private static final int MIN_KEY_BYTES = 32;
    private static final String PROTOCOL = "ingot-session-authority-v1";
    private static final ObjectMapper MAPPER = JsonMapper.builder().addModule(new JavaTimeModule())
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY).enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
    private SessionAuthoritySignature() { }

    /** 以独立服务密钥签名已知DTO，不包含凭据日志。 */
    public static String sign(String secret, String keyId, String signedAt, String method, String path, Object payload) {
        try {
            byte[] key = Base64.getDecoder().decode(secret);
            if (key.length < MIN_KEY_BYTES) throw new IllegalArgumentException("Authority service key is too short");
            Mac mac = Mac.getInstance(HMAC); mac.init(new SecretKeySpec(key, HMAC));
            for (String value : new String[]{PROTOCOL, keyId, signedAt, method, path}) {
                byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
                mac.update(Integer.toString(encoded.length).getBytes(StandardCharsets.US_ASCII)); mac.update((byte) ':'); mac.update(encoded);
            }
            mac.update(MAPPER.writeValueAsBytes(payload));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal());
        } catch (GeneralSecurityException | JsonProcessingException exception) { throw new IllegalStateException("Authority service signing unavailable"); }
    }

    /** 常量时间比较，不泄露密钥、token或原始请求。 */
    public static boolean matches(String expected, String actual) {
        return actual != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), actual.getBytes(StandardCharsets.US_ASCII));
    }

    /** 客户端在HTTP编码后还原为同一已知DTO，缺省字段参与同一语义签名。 */
    public static <T> T decode(byte[] body, Class<T> type) {
        try { return MAPPER.readValue(body, type); }
        catch (java.io.IOException exception) { throw new IllegalStateException("Invalid authority service payload"); }
    }
}
