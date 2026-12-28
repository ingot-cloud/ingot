package com.ingot.cloud.auth.ledger;

import com.ingot.framework.commons.utils.SecretPolicy;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * <p>使用外置持久密钥加密账本凭据并计算隔离用途的 HMAC 索引。</p>
 * @author jy
 * @since 1.0.0
 */
public final class LedgerCryptography {
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final String AES = "AES";
    private static final String HMAC = "HmacSHA256";
    private static final String FORMAT = "1";
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int PARTS = 4;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final String currentKeyId;
    private final boolean migration;
    private final Map<String, SecretKeySpec> keys;
    private final SecretKeySpec indexKey;

    /** 密钥必须为独立的 256 位 Base64 值；历史解密密钥保留至相关凭据到期。 */
    public LedgerCryptography(String currentKeyId, Map<String, String> encryptionKeys, String indexKeyBase64) {
        this(currentKeyId, encryptionKeys, indexKeyBase64, false);
    }

    LedgerCryptography(String currentKeyId, Map<String, String> encryptionKeys, String indexKeyBase64, boolean migration) {
        this.migration = migration;
        if (currentKeyId == null || !currentKeyId.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("Invalid ledger encryption key id");
        var copied = new java.util.HashMap<String, SecretKeySpec>();
        encryptionKeys.forEach((id, key) -> copied.put(id, new SecretKeySpec(decodeKey(key), AES)));
        if (copied.keySet().stream().anyMatch(id -> !id.matches("[A-Za-z0-9_-]{1,64}"))
                || new java.util.HashSet<>(copied.values()).size() != copied.size())
            throw new IllegalArgumentException("Invalid or duplicate ledger key");
        if (!copied.containsKey(currentKeyId)) throw new IllegalArgumentException("Current ledger key missing");
        byte[] index = decodeKey(indexKeyBase64);
        if (copied.values().stream().anyMatch(key -> java.security.MessageDigest.isEqual(key.getEncoded(), index)))
            throw new IllegalArgumentException("Ledger encryption and index keys must differ");
        this.currentKeyId = currentKeyId;
        this.keys = Map.copyOf(copied);
        this.indexKey = new SecretKeySpec(index, HMAC);
    }

    /** 按用途隔离索引；不得把输入或结果输出到普通日志。 */
    public String digest(String purpose, String value) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(indexKey);
            mac.update(purpose.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 0);
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException exception) { throw new IllegalStateException("Ledger HMAC unavailable", exception); }
    }

    String writingKey() {
        String id = SecretPolicy.active(SecretPolicy.LEDGER, currentKeyId);
        if (!keys.containsKey(id)) throw new IllegalStateException("Current ledger key missing");
        return id;
    }

    /** 每次使用独立随机 IV，绑定表、主键、实例、版本和完整索引。 */
    public String encrypt(String plaintext, String aad) {
        String writing = writingKey();
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, keys.get(writing), new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            return String.join(":", FORMAT, writing, encode(iv), encode(cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8))));
        } catch (GeneralSecurityException exception) { throw new IllegalStateException("Ledger encryption unavailable", exception); }
    }

    static final class IntegrityFailure extends IllegalStateException {
        final boolean unavailableKey;

        IntegrityFailure(boolean unavailableKey) {
            super("Ledger ciphertext authentication failed");
            this.unavailableKey = unavailableKey;
        }
    }

    /** 未知密钥、格式或 AAD 不一致一律失败，不尝试明文或旧缓存。 */
    public String decrypt(String envelope, String aad) {
        String[] parts = envelope.split(":", -1);
        if (parts.length != PARTS || !FORMAT.equals(parts[0])) throw new IntegrityFailure(false);
        if (!keys.containsKey(parts[1]) || !(SecretPolicy.allows(SecretPolicy.LEDGER, parts[1])
                || (migration && SecretPolicy.migrationSource(parts[1])))) throw new IntegrityFailure(true);
        try {
            byte[] iv = Base64.getUrlDecoder().decode(parts[2]);
            if (iv.length != IV_BYTES) throw new IllegalArgumentException("Invalid IV length");
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, keys.get(parts[1]), new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(Base64.getUrlDecoder().decode(parts[3])), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw new IntegrityFailure(false);
        }
    }

    private static byte[] decodeKey(String value) {
        byte[] decoded = Base64.getDecoder().decode(value);
        if (decoded.length != KEY_BYTES) throw new IllegalArgumentException("Ledger key must contain 256 bits");
        return decoded;
    }
    private static String encode(byte[] value) { return Base64.getUrlEncoder().withoutPadding().encodeToString(value); }
}
