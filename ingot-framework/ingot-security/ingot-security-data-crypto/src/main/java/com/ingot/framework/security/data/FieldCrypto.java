package com.ingot.framework.security.data;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.commons.utils.SecretPolicy;

/**
 * <p>业务库独享的不可变字段密钥环，写入选用活动版本，读取逐次检查策略和行上下文。</p>
 * @author jy
 * @since 1.0.0
 */
public final class FieldCrypto {
    private static final String FORMAT = "F1";
    private static final String MAC = "HmacSHA256";
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODE = Base64.getUrlEncoder().withoutPadding();
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final String scope;
    private final String domain;
    private final String active;
    private final String indexId;
    private final SecretKeySpec indexKey;
    private final Map<String, Material> keys;

    /** <p>绑定一个版本的固定套件和材料，禁止输出密钥。</p>
     * @author jy
     * @since 1.0.0
     */
    private record Material(FieldSuite suite, SecretKeySpec key) {}

    /** <p>由后端实体及持久化映射决定字段归属，null 租户仅用于全局数据。</p>
     * @author jy
     * @since 1.0.0
     */
    public record Column(String table, String column, Number tenant) {
        /** 约束物理标识和租户主键。 */
        public Column {
            if (!ID.matcher(table).matches() || !ID.matcher(column).matches()
                    || tenant != null && !tenant.toString().matches("[1-9][0-9]*")) throw invalid();
        }
    }

    /** 从受控私有文件读取，异常不携带原始文件、输入值或 Jackson 上下文。 */
    public static FieldCrypto load(Path path, String domain) {
        try {
            if (!Files.isRegularFile(path) || Files.size(path) > 65536) throw invalid();
            var crypto = new FieldCrypto(Files.readAllBytes(path), domain);
            // 在读取空表或处理首次平台种子前，拒绝错挂的其他实例密钥环。
            String expected = System.getenv("INGOT_FIELD_SCOPE");
            if (expected != null && !expected.equals(crypto.scope)) throw invalid();
            return crypto;
        } catch (IOException | RuntimeException failure) {
            throw invalid();
        }
    }

    FieldCrypto(byte[] json, String expectedDomain) throws IOException {
        var root = JSON.readTree(json);
        scope = root.required("scope").textValue();
        if (scope == null || !scope.matches("(?:dev:|test:|prod:)?[A-Za-z0-9_-][A-Za-z0-9._-]{0,63}")
                || !SecretPolicy.matchesScope(scope)) throw invalid();
        domain = identifier(root.required("domain").textValue());
        if (!domain.equals(expectedDomain)) throw invalid();
        active = identifier(root.required("active").textValue());
        indexId = identifier(root.required("indexId").textValue());
        byte[] index = root.required("indexKey").binaryValue();
        if (index.length != 32) throw invalid();
        indexKey = new SecretKeySpec(index, MAC);
        var seen = new HashSet<ByteBuffer>();
        seen.add(ByteBuffer.wrap(index));
        var ring = new HashMap<String, Material>();
        var entries = root.required("keys");
        if (!entries.isObject() || entries.size() > 128) throw invalid();
        for (var entry : entries.properties()) {
            var suite = FieldSuite.getEnum(entry.getValue().required("suite").textValue());
            byte[] key = entry.getValue().required("key").binaryValue();
            if (key.length != suite.getKeyBytes() || !seen.add(ByteBuffer.wrap(key))) throw invalid();
            ring.put(identifier(entry.getKey()), new Material(suite, new SecretKeySpec(key, suite.getAlgorithm())));
        }
        keys = Map.copyOf(ring);
        if (!keys.containsKey(active)) throw invalid();
        writingKey();
        requireIndex();
    }

    private static String identifier(String value) {
        if (value == null || !ID.matcher(value).matches()) throw invalid();
        return value;
    }

    private String writingKey() {
        String id = SecretPolicy.active("field-" + domain, active);
        material(id);
        return id;
    }

    private Material material(String id) {
        var material = keys.get(id);
        if (material == null || !SecretPolicy.permitsSuite("field-" + domain, id, material.suite.getValue())) {
            throw invalid();
        }
        return material;
    }

    private void requireIndex() {
        String purpose = "fieldindex-" + domain;
        if (!indexId.equals(SecretPolicy.active(purpose, indexId))
                || !SecretPolicy.permitsSuite(purpose, indexId, "HMAC-SHA256")) throw invalid();
    }

    /** 加密一条记录的原始字节，调用方负责决定空值是否写入。 */
    public String encrypt(Column field, Number id, byte[] plain) {
        String kid = writingKey();
        Material material = material(kid);
        String header = FORMAT + "." + material.suite.getValue() + "." + kid + ".";
        byte[] iv = new byte[FieldSuite.IV_BYTES];
        RANDOM.nextBytes(iv);
        try {
            byte[] result = material.suite.apply(Cipher.ENCRYPT_MODE, material.key, iv, aad(header, field, id), plain);
            return header + ENCODE.encodeToString(ByteBuffer.allocate(iv.length + result.length).put(iv).put(result).array());
        } catch (GeneralSecurityException ex) {
            throw invalid();
        }
    }

    /** 只接受规范、已授权且通过认证的密文。 */
    public byte[] decrypt(Column field, Number id, String envelope) {
        try {
            String[] parts = envelope.split("\\.", 4);
            if (parts.length != 4 || !FORMAT.equals(parts[0])) throw invalid();
            Material material = material(identifier(parts[2]));
            if (!material.suite.getValue().equals(parts[1])) throw invalid();
            byte[] raw = Base64.getUrlDecoder().decode(parts[3]);
            if (raw.length < FieldSuite.IV_BYTES + FieldSuite.TAG_BYTES
                    || !ENCODE.encodeToString(raw).equals(parts[3])) throw invalid();
            String header = envelope.substring(0, envelope.length() - parts[3].length());
            return material.suite.apply(Cipher.DECRYPT_MODE, material.key, Arrays.copyOf(raw, FieldSuite.IV_BYTES),
                    aad(header, field, id), Arrays.copyOfRange(raw, FieldSuite.IV_BYTES, raw.length));
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw invalid();
        }
    }

    /** 按字段和可信租户隔离等值索引，调用方先规范化业务值。 */
    public String index(Column field, String canonical) {
        requireIndex();
        try {
            Mac mac = Mac.getInstance(MAC);
            mac.init(indexKey);
            return HexFormat.of().formatHex(mac.doFinal(pack("I1", scope, domain, indexId, field.table,
                    field.column, Objects.toString(field.tenant, "global"), canonical)));
        } catch (GeneralSecurityException ex) {
            throw invalid();
        }
    }

    private byte[] aad(String header, Column field, Number id) {
        if (id == null || !id.toString().matches("[1-9][0-9]*")) throw invalid();
        return pack(header, scope, domain, field.table, field.column, Objects.toString(field.tenant, "global"), id.toString());
    }

    private static byte[] pack(String... parts) {
        var bytes = Arrays.stream(parts).map(v -> v.getBytes(StandardCharsets.UTF_8)).toList();
        ByteBuffer data = ByteBuffer.allocate(bytes.stream().mapToInt(v -> Integer.BYTES + v.length).sum());
        bytes.forEach(v -> data.putInt(v.length).put(v));
        return data.array();
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("数据库字段加密材料或认证无效");
    }
}
