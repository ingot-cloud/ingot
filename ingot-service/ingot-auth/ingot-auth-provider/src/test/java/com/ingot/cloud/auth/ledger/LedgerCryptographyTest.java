package com.ingot.cloud.auth.ledger;

import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证账本凭据不因复制密文、换行键或密钥轮换失去用途隔离。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerCryptographyTest {
    @Test
    void randomizedCiphertextIsBoundToIdentityAndVersion() {
        var crypto = crypto();
        String first = crypto.encrypt("secret-token", "session:one:v1");
        assertNotEquals(first, crypto.encrypt("secret-token", "session:one:v1"));
        assertFalse(first.contains("secret-token"));
        assertEquals("secret-token", crypto.decrypt(first, "session:one:v1"));
        assertThrows(IllegalStateException.class, () -> crypto.decrypt(first, "session:two:v1"));
        assertThrows(IllegalStateException.class, () -> crypto.decrypt(first, "session:one:v2"));
        assertThrows(IllegalStateException.class, () -> crypto.decrypt(first + "x", "session:one:v1"));
    }

    @Test
    void historicalKeyMustBeAvailableAfterRestartAndRotation() {
        var before = crypto();
        String saved = before.encrypt("credential", "aad");
        var after = new LedgerCryptography("next", Map.of("first", key(1), "next", key(3)), key(2));
        assertEquals("credential", after.decrypt(saved, "aad"));
        String next = after.encrypt("new", "aad");
        assertThrows(IllegalStateException.class, () -> before.decrypt(next, "aad"));
        var partial = new LedgerCryptography("next", Map.of("next", key(3)), key(2));
        assertThrows(IllegalStateException.class, () -> partial.decrypt(saved, "aad"));
        assertEquals("new", partial.decrypt(next, "aad"));
        assertThrows(IllegalStateException.class, () -> after.decrypt("credential", "aad"));
    }

    @Test
    void purposeAndKeySeparationAreMandatory() {
        var crypto = crypto();
        assertEquals(64, crypto.digest("AT", "value").length());
        assertNotEquals(crypto.digest("AT", "value"), crypto.digest("RT", "value"));
        assertEquals(crypto.digest("AT", "value"), crypto().digest("AT", "value"));
        assertThrows(IllegalArgumentException.class, () -> new LedgerCryptography("first", Map.of("first", key(1)), key(1)));
        assertThrows(IllegalArgumentException.class, () -> new LedgerCryptography("absent", Map.of("first", key(1)), key(2)));
        assertThrows(IllegalArgumentException.class, () -> new LedgerCryptography("first", Map.of("first", "YQ=="), key(2)));
    }

    private LedgerCryptography crypto() { return new LedgerCryptography("first", Map.of("first", key(1)), key(2)); }
    private String key(int value) {
        byte[] bytes = new byte[32];
        java.util.Arrays.fill(bytes, (byte) value);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
