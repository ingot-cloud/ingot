package com.ingot.framework.security.data;

import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

import com.baomidou.mybatisplus.core.handlers.CompositeEnumTypeHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>固定 GCM 向量，验证策略边界、跨套件读取和索引隔离。</p>
 * @author jy
 * @since 1.0.0
 */
class FieldCryptoTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final FieldCrypto.Column PHONE = new FieldCrypto.Column("accounts", "phone", 5);
    private static final byte[] PAYLOAD = HEX.parseHex("0001fffede80");

    @Test
    void rfc8998AppendixA1() throws Exception {
        var key = new SecretKeySpec(HEX.parseHex("0123456789ABCDEFFEDCBA9876543210"), "SM4");
        byte[] iv = HEX.parseHex("00001234567800000000ABCD");
        byte[] aad = HEX.parseHex("FEEDFACEDEADBEEFFEEDFACEDEADBEEFABADDAD2");
        byte[] plain = HEX.parseHex("AAAAAAAAAAAAAAAABBBBBBBBBBBBBBBBCCCCCCCCCCCCCCCCDDDDDDDDDDDDDDDD"
                + "EEEEEEEEEEEEEEEEFFFFFFFFFFFFFFFFEEEEEEEEEEEEEEEEAAAAAAAAAAAAAAAA");
        byte[] cipher = HEX.parseHex("17F399F08C67D5EE19D0DC9969C4BB7D5FD46FD3756489069157B282BB200735"
                + "D82710CA5C22F0CCFA7CBF93D496AC15A56834CBCF98C397B4024A2691233B8D83DE3541E4C2B58177E065A9BF7B62EC");
        assertArrayEquals(cipher, FieldSuite.SM4GCM.apply(Cipher.ENCRYPT_MODE, key, iv, aad, plain));
        assertArrayEquals(plain, FieldSuite.SM4GCM.apply(Cipher.DECRYPT_MODE, key, iv, aad, cipher));
    }

    @Test
    void suitesAndRotation() throws Exception {
        FieldCrypto aes = ring("a"), sm4 = ring("s");
        for (var c : new FieldCrypto[]{aes, sm4}) {
            String value = c.encrypt(PHONE, 10, PAYLOAD);
            assertTrue(value.startsWith(c == aes ? "F1.AES256GCM.a." : "F1.SM4GCM.s."));
            assertNotEquals(value, c.encrypt(PHONE, 10, PAYLOAD));
            assertArrayEquals(PAYLOAD, sm4.decrypt(PHONE, 10L, value));
            assertThrows(IllegalStateException.class, () -> c.decrypt(PHONE, 11, value));
            for (var wrong : new FieldCrypto.Column[]{new FieldCrypto.Column("accounts", "phone", 6),
                    new FieldCrypto.Column("accounts", "email", 5), new FieldCrypto.Column("b", "phone", 5)}) {
                assertThrows(IllegalStateException.class, () -> c.decrypt(wrong, 10, value));
                assertNotEquals(c.index(PHONE, "x"), c.index(wrong, "x"));
            }
            for (String invalid : new String[]{"text", value + "A", value + "=", value.replace("F1", "F2"),
                    value.replace("GCM", "ECB"), value.replaceFirst("\\.[as]\\.", ".unknown.")}) {
                assertThrows(IllegalStateException.class, () -> c.decrypt(PHONE, 10, invalid));
            }
        }
        var differentKey = new FieldCrypto(config("s", key(32, 3), key(16, 9)), "iam");
        assertThrows(IllegalStateException.class,
                () -> differentKey.decrypt(PHONE, 10, sm4.encrypt(PHONE, 10, PAYLOAD)));
        assertEquals(aes.index(PHONE, "q"), sm4.index(PHONE, "q"));
        assertThrows(IllegalStateException.class, () -> ring("missing"));
        assertThrows(IllegalStateException.class, () -> new FieldCrypto(config("a", key(32, 1), key(16, 2)), "iam"));
        assertThrows(IllegalStateException.class, () -> new FieldCrypto(config("s", key(32, 3), key(32, 2)), "iam"));
        assertThrows(IllegalStateException.class, () -> new FieldCrypto(config("s", key(32, 3), key(16, 2)), "member"));
    }

    @Test
    void stableSuiteValues() throws Exception {
        ObjectMapper json = new ObjectMapper();
        for (var suite : FieldSuite.values()) {
            assertEquals(suite, json.readValue(json.writeValueAsBytes(suite), FieldSuite.class));
        }
        assertThrows(IllegalArgumentException.class, () -> FieldSuite.getEnum("sm4"));
        assertNotNull(new CompositeEnumTypeHandler<>(FieldSuite.class));
    }

    private FieldCrypto ring(String active) throws Exception {
        return new FieldCrypto(config(active, key(32, 3), key(16, 2)), "iam");
    }

    private byte[] config(String active, String index, String sm4) {
        return """
                {"scope":"test","domain":"iam","active":"%s","indexId":"i","indexKey":"%s",
                 "keys":{"a":{"suite":"AES256GCM","key":"%s"},"s":{"suite":"SM4GCM","key":"%s"}}}
                """.formatted(active, index, key(32, 1), sm4).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private String key(int length, int marker) {
        byte[] raw = new byte[length];
        Arrays.fill(raw, (byte) marker);
        return Base64.getEncoder().encodeToString(raw);
    }
}
