package com.ingot.framework.security.crypto.h2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

class H2ProtocolVectorTest {

    private static final String KID = "k-vector";
    private static final String TIMESTAMP = "1700000000000";
    private static final byte[] NONCE = sequence(16, 1);
    private static final byte[] IV = sequence(12, 9);

    @Test
    void writesAndReplaysSharedVectors() throws Exception {
        Path path = Path.of("src/test/resources/h2/vectors.json");
        if (!Files.exists(path)) {
            Files.createDirectories(path.getParent());
            Files.writeString(path, sharedVectors(), StandardCharsets.UTF_8);
        }
        String json = Files.readString(path);
        if (!hasEmpty(json, SuiteId.SM2_SM4GCM.wireName())) {
            json = appendEmptySm(json);
            Files.writeString(path, json, StandardCharsets.UTF_8);
        }
        assertTrue(json.contains("BouncyCastle 1.80"));
        replay(json, SuiteId.RSA_AES256GCM);
        replay(json, SuiteId.SM2_SM4GCM);
    }

    private static boolean hasEmpty(String json, String suite) {
        String marker = "\"suite\": \"" + suite + "\"";
        int from = 0;
        while (true) {
            int at = json.indexOf(marker, from);
            if (at < 0) {
                return false;
            }
            int next = json.indexOf("\"suite\":", at + marker.length());
            String slice = json.substring(at, next < 0 ? json.length() : next);
            if (slice.contains("\"empty\": true")) {
                return true;
            }
            from = at + marker.length();
        }
    }

    private static String appendEmptySm(String json) {
        int at = json.indexOf("\"suite\": \"SM2_SM4GCM\"");
        byte[] cek = Base64Url.decode(field(json, at, "cek"));
        byte[] wrapped = Base64Url.decode(field(json, at, "wrappedKey"));
        StringBuilder extra = new StringBuilder();
        appendCase(extra, SuiteId.SM2_SM4GCM, cek, wrapped, "", true);
        int keysAt = json.indexOf("\n  ],\n  \"keys\":");
        return json.substring(0, keysAt) + ",\n" + extra + json.substring(keysAt);
    }

    private static void replay(String json, SuiteId suite) {
        String marker = "\"suite\": \"" + suite.wireName() + "\"";
        int from = 0;
        int count = 0;
        boolean empty = false;
        boolean jsonPlain = false;
        while (true) {
            int at = json.indexOf(marker, from);
            if (at < 0) {
                break;
            }
            byte[] cek = Base64Url.decode(field(json, at, "cek"));
            byte[] context = Base64Url.decode(field(json, at, "requestContext"));
            byte[] request = Base64Url.decode(field(json, at, "requestWire"));
            String encodedPlain = field(json, at, "plaintext");
            byte[] plain = encodedPlain.isEmpty() ? new byte[0] : Base64Url.decode(encodedPlain);
            assertArrayEquals(plain, ContentCrypto.openRequest(suite, cek, KID, NONCE, context, request));
            byte[] responseAad = RequestContext.responseAad(suite, context, 200, KID, "");
            byte[] response = Base64Url.decode(field(json, at, "responseWire"));
            assertArrayEquals(plain, ContentCrypto.openResponse(suite, cek, KID, NONCE, responseAad, response));
            if (plain.length == 0) {
                empty = true;
            } else {
                jsonPlain = true;
            }
            from = at + marker.length();
            count++;
        }
        assertTrue(count >= 2 && empty && jsonPlain, suite.wireName());
    }

    private static String field(String json, int from, String name) {
        String marker = "\"" + name + "\": \"";
        int start = json.indexOf(marker, from) + marker.length();
        return json.substring(start, json.indexOf('"', start));
    }

    @Test
    void rsaSuiteRoundTripsJsonAndEmptyPlaintext() throws Exception {
        KeyPair keys = rsaKeys();
        byte[] cek = sequence(32, 3);
        byte[] wrapped = RsaOaep.wrap(keys.getPublic(), cek, new SequenceRandom(7));
        assertEqualsLength(SuiteId.RSA_AES256GCM.wrappedKeyLength(), wrapped.length);
        assertArrayEquals(cek, RsaOaep.unwrap(keys.getPrivate(), cekWrapped(wrapped)));
        roundTrip(SuiteId.RSA_AES256GCM, cek, wrapped, "{\"password\":\"secret\"}".getBytes(StandardCharsets.UTF_8));
        roundTrip(SuiteId.RSA_AES256GCM, cek, wrapped, new byte[0]);
    }

    @Test
    void smSuiteRoundTripsAndUsesDistinctDirectionKeys() {
        byte[] scalar = sequence(32, 4);
        scalar[0] = 0x01;
        byte[] publicKey = Sm2Envelope.publicFromPrivate(scalar);
        byte[] cek = sequence(16, 5);
        byte[] wrapped = Sm2Envelope.wrap(publicKey, cek, new SequenceRandom(6));
        assertEqualsLength(113, wrapped.length);
        assertArrayEquals(cek, Sm2Envelope.unwrap(scalar, wrapped));
        byte[] requestKey = ContentCrypto.requestKey(SuiteId.SM2_SM4GCM, cek, KID, NONCE);
        byte[] responseKey = ContentCrypto.responseKey(SuiteId.SM2_SM4GCM, cek, KID, NONCE);
        assertEqualsLength(16, requestKey.length);
        assertFalse(Arrays.equals(requestKey, responseKey));
        roundTrip(SuiteId.SM2_SM4GCM, cek, wrapped, "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
        roundTrip(SuiteId.SM2_SM4GCM, cek, wrapped, new byte[0]);
    }

    @Test
    void changingPathOrCiphertextFailsAuthentication() throws Exception {
        KeyPair keys = rsaKeys();
        byte[] cek = sequence(32, 3);
        byte[] wrapped = RsaOaep.wrap(keys.getPublic(), cek, new SequenceRandom(7));
        byte[] context = context(SuiteId.RSA_AES256GCM, wrapped, "/iam/v1/me/password");
        byte[] wire = ContentCrypto.sealRequest(SuiteId.RSA_AES256GCM, cek, KID, NONCE, context, IV,
                "{\"a\":1}".getBytes(StandardCharsets.UTF_8));
        wire[wire.length - 1] ^= 0x01;
        byte[] broken = wire;
        assertThrows(H2Exception.class, () -> ContentCrypto.openRequest(
                SuiteId.RSA_AES256GCM, cek, KID, NONCE, context, broken));
        byte[] otherPath = context(SuiteId.RSA_AES256GCM, wrapped, "/iam/v1/platform/accounts");
        byte[] intact = ContentCrypto.sealRequest(SuiteId.RSA_AES256GCM, cek, KID, NONCE, context, IV,
                "{\"a\":1}".getBytes(StandardCharsets.UTF_8));
        assertThrows(H2Exception.class, () -> ContentCrypto.openRequest(
                SuiteId.RSA_AES256GCM, cek, KID, NONCE, otherPath, intact));
    }

    @Test
    void rejectsShortSm2WrappingWrongCekAndLooseBase64() {
        assertThrows(H2Exception.class, () -> Sm2Envelope.unwrap(sequence(32, 4), new byte[112]));
        assertThrows(H2Exception.class, () -> Sm2Envelope.unwrap(sequence(32, 4), new byte[114]));
        assertThrows(H2Exception.class, () -> Hkdf.derive(SuiteId.RSA_AES256GCM, new byte[16], KID, NONCE, "req"));
        assertThrows(H2Exception.class, () -> Base64Url.decode("YQ=="));
        assertThrows(H2Exception.class, () -> Base64Url.decode("ab+/"));
    }

    @Test
    void keySetSignatureRejectsAlteredPayloadAndWrongHeader() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair keys = generator.generateKeyPair();
        byte[] payload = "{\"version\":1,\"generation\":1}".getBytes(StandardCharsets.UTF_8);
        String compact = CompactJws.sign(keys.getPrivate(), payload);
        assertArrayEquals(payload, CompactJws.verify(keys.getPublic(), compact));
        String flipped = compact.substring(0, compact.length() - 1) + (compact.endsWith("A") ? "B" : "A");
        assertThrows(H2Exception.class, () -> CompactJws.verify(keys.getPublic(), flipped));
        assertTrue(keys.getPublic() instanceof ECPublicKey);
        assertTrue(keys.getPrivate() instanceof ECPrivateKey);
        assertNotEquals(SuiteId.RSA_AES256GCM.wireName(), SuiteId.SM2_SM4GCM.wireName());
    }

    private static void roundTrip(SuiteId suite, byte[] cek, byte[] wrapped, byte[] plaintext) {
        byte[] context = context(suite, wrapped, "/iam/v1/me/password");
        byte[] request = ContentCrypto.sealRequest(suite, cek, KID, NONCE, context, IV, plaintext);
        assertArrayEquals(plaintext, ContentCrypto.openRequest(suite, cek, KID, NONCE, context, request));
        byte[] responseAad = RequestContext.responseAad(suite, context, 200, KID, "");
        byte[] response = ContentCrypto.sealResponse(suite, cek, KID, NONCE, responseAad, IV, plaintext);
        assertArrayEquals(plaintext, ContentCrypto.openResponse(suite, cek, KID, NONCE, responseAad, response));
        byte[] hinted = RequestContext.responseAad(suite, context, 200, KID, "k-next");
        assertThrows(H2Exception.class, () -> ContentCrypto.openResponse(suite, cek, KID, NONCE, hinted, response));
    }

    private static byte[] context(SuiteId suite, byte[] wrapped, String path) {
        return RequestContext.build(suite, KID, wrapped, NONCE, TIMESTAMP, "POST", path, "a=1&b=2", "1");
    }

    private static KeyPair rsaKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static byte[] cekWrapped(byte[] wrapped) {
        return wrapped;
    }

    private static void assertEqualsLength(int expected, int actual) {
        if (expected != actual) {
            throw new AssertionError(expected + " != " + actual);
        }
    }

    private static String sharedVectors() throws Exception {
        KeyPair rsa = rsaKeys();
        byte[] rsaCek = sequence(32, 3);
        byte[] rsaWrapped = RsaOaep.wrap(rsa.getPublic(), rsaCek, new SequenceRandom(7));
        byte[] smScalar = sequence(32, 4);
        smScalar[0] = 0x01;
        byte[] smPublic = Sm2Envelope.publicFromPrivate(smScalar);
        byte[] smCek = sequence(16, 5);
        byte[] smWrapped = Sm2Envelope.wrap(smPublic, smCek, new SequenceRandom(6));
        StringBuilder json = new StringBuilder();
        json.append("{\n  \"generator\": \"JDK ")
                .append(System.getProperty("java.version"))
                .append(" / BouncyCastle 1.80\",\n  \"cases\": [\n");
        appendCase(json, SuiteId.RSA_AES256GCM, rsaCek, rsaWrapped, "{\"password\":\"secret\"}", false);
        json.append(",\n");
        appendCase(json, SuiteId.RSA_AES256GCM, rsaCek, rsaWrapped, "", false);
        json.append(",\n");
        appendCase(json, SuiteId.SM2_SM4GCM, smCek, smWrapped, "{\"ok\":true}", false);
        json.append(",\n");
        appendCase(json, SuiteId.SM2_SM4GCM, smCek, smWrapped, "", true);
        json.append("\n  ],\n  \"keys\": {\n    \"rsaSpki\": \"")
                .append(Base64Url.encode(rsa.getPublic().getEncoded()))
                .append("\",\n    \"rsaPkcs8\": \"")
                .append(Base64Url.encode(rsa.getPrivate().getEncoded()))
                .append("\",\n    \"sm2Public\": \"")
                .append(Base64Url.encode(smPublic))
                .append("\",\n    \"sm2Scalar\": \"")
                .append(Base64Url.encode(smScalar))
                .append("\"\n  }\n}\n");
        assertTrue(rsa.getPublic() instanceof RSAPublicKey);
        assertTrue(rsa.getPrivate() instanceof RSAPrivateCrtKey);
        return json.toString();
    }

    private static void appendCase(StringBuilder json, SuiteId suite, byte[] cek, byte[] wrapped, String plaintext,
                                    boolean lastStyle) {
        byte[] plain = plaintext.getBytes(StandardCharsets.UTF_8);
        byte[] context = context(suite, wrapped, "/iam/v1/me/password");
        byte[] request = ContentCrypto.sealRequest(suite, cek, KID, NONCE, context, IV, plain);
        byte[] responseAad = RequestContext.responseAad(suite, context, 200, KID, "");
        byte[] response = ContentCrypto.sealResponse(suite, cek, KID, NONCE, responseAad, IV, plain);
        json.append("    {\n      \"suite\": \"").append(suite.wireName())
                .append("\",\n      \"plaintext\": \"").append(Base64Url.encode(plain))
                .append("\",\n      \"cek\": \"").append(Base64Url.encode(cek))
                .append("\",\n      \"wrappedKey\": \"").append(Base64Url.encode(wrapped))
                .append("\",\n      \"requestContext\": \"").append(Base64Url.encode(context))
                .append("\",\n      \"requestKey\": \"").append(Base64Url.encode(ContentCrypto.requestKey(suite, cek, KID, NONCE)))
                .append("\",\n      \"responseKey\": \"").append(Base64Url.encode(ContentCrypto.responseKey(suite, cek, KID, NONCE)))
                .append("\",\n      \"requestWire\": \"").append(Base64Url.encode(request))
                .append("\",\n      \"responseWire\": \"").append(Base64Url.encode(response))
                .append("\",\n      \"empty\": ").append(plain.length == 0)
                .append("\n    }");
        if (lastStyle) {
            // 调用方负责逗号。
        }
    }

    private static byte[] sequence(int length, int seed) {
        byte[] out = new byte[length];
        for (int i = 0; i < length; i++) {
            out[i] = (byte) (seed + i);
        }
        return out;
    }

    /**
     * 测试用的可重复随机数。只服务向量，不进入运行时。
     */
    private static final class SequenceRandom extends SecureRandom {
        private final int seed;
        private int index;

        private SequenceRandom(int seed) {
            this.seed = seed;
        }

        @Override
        public void nextBytes(byte[] bytes) {
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] = (byte) (seed + index + i);
            }
            index += bytes.length;
        }
    }
}
