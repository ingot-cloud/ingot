package com.ingot.framework.security.crypto.h2;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 验签后的传输公钥清单。只接受协议第 11 节的字段和取值。
 */
public final class KeySetManifest {

    public static final int MAX_LIFETIME_SECONDS = 2_592_000;
    public static final long MAX_SAFE_INTEGER = 9007199254740991L;

    private static final Set<String> DOCUMENT_FIELDS = Set.of(
            "version", "purpose", "audience", "generation", "issuedAt", "notBefore", "expiresAt", "activeKid", "keys");
    private static final Set<String> KEY_FIELDS = Set.of("kid", "suite", "keyFormat", "publicKey", "status");

    private final long generation;
    private final String activeKid;
    private final long issuedAt;
    private final long notBefore;
    private final long expiresAt;
    private final byte[] payload;
    private final Map<String, Key> keys;

    private KeySetManifest(long generation, String activeKid, long issuedAt, long notBefore, long expiresAt,
                            byte[] payload, Map<String, Key> keys) {
        this.generation = generation;
        this.activeKid = activeKid;
        this.issuedAt = issuedAt;
        this.notBefore = notBefore;
        this.expiresAt = expiresAt;
        this.payload = payload;
        this.keys = keys;
    }

    public long generation() {
        return generation;
    }

    long expiresAt() {
        return expiresAt;
    }

    public String activeKid() {
        return activeKid;
    }

    public byte[] payload() {
        return payload.clone();
    }

    public Map<String, Key> keys() {
        return keys;
    }

    public static KeySetManifest verify(String body, List<PublicKey> roots, long nowSeconds) {
        if (body == null || body.isBlank() || roots == null || roots.isEmpty()) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "清单或根公钥为空");
        }
        byte[] payload = verifySignatures(body, roots);
        return parse(payload, nowSeconds);
    }

    private static byte[] verifySignatures(String body, List<PublicKey> roots) {
        if (body.indexOf('\n') < 0) {
            return verifyOne(body, roots).payload();
        }
        int split = body.indexOf('\n');
        if (split == 0 || split != body.lastIndexOf('\n') || split == body.length() - 1) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "双签清单格式不正确");
        }
        Verified first = verifyOne(body.substring(0, split), roots);
        Verified second = verifyOne(body.substring(split + 1), roots);
        if (first.root().equals(second.root())) {
            throw new H2Exception(H2Exception.Kind.INTEGRITY, "双签必须来自不同根");
        }
        if (!Canonical.equal(first.payload(), second.payload())) {
            throw new H2Exception(H2Exception.Kind.INTEGRITY, "双签清单的 payload 不一致");
        }
        return first.payload();
    }

    /** 保留验签所用的根，防止同一根的两个签名被当成轮换双签。 */
    private record Verified(PublicKey root, byte[] payload) {
    }

    private static Verified verifyOne(String compact, List<PublicKey> roots) {
        H2Exception last = null;
        for (PublicKey root : roots) {
            try {
                return new Verified(root, CompactJws.verify(root, compact));
            } catch (H2Exception ex) {
                last = ex;
            }
        }
        if (last == null) {
            throw new H2Exception(H2Exception.Kind.INTEGRITY, "清单签名无效");
        }
        throw last;
    }

    private static KeySetManifest parse(byte[] payload, long nowSeconds) {
        JsonNode document = readObject(payload);
        requireFields(document, DOCUMENT_FIELDS);
        if (!document.get("version").isIntegralNumber()
                || !document.get("version").canConvertToInt()
                || document.get("version").intValue() != 1) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "清单版本不是 1");
        }
        if (!"transport-crypto".equals(text(document, "purpose"))) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "清单用途不正确");
        }
        if (!"shared".equals(text(document, "audience"))) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "清单受众不正确");
        }
        long generation = integral(document.get("generation"), "generation");
        if (generation < 1 || generation > MAX_SAFE_INTEGER) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "清单世代无效");
        }
        long issuedAt = integral(document.get("issuedAt"), "issuedAt");
        long notBefore = integral(document.get("notBefore"), "notBefore");
        long expiresAt = integral(document.get("expiresAt"), "expiresAt");
        if (issuedAt < 0 || notBefore < 0 || expiresAt < 0
                || issuedAt > notBefore || notBefore >= expiresAt
                || expiresAt - notBefore > MAX_LIFETIME_SECONDS) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "清单时间无效");
        }
        if (nowSeconds < notBefore || nowSeconds >= expiresAt) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "清单不在有效期内");
        }
        String activeKid = text(document, "activeKid");
        if (!activeKid.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "activeKid 格式无效");
        }
        Map<String, Key> keys = readKeys(document.get("keys"), activeKid);
        return new KeySetManifest(generation, activeKid, issuedAt, notBefore, expiresAt, payload, keys);
    }

    private static Map<String, Key> readKeys(JsonNode node, String activeKid) {
        if (node == null || !node.isArray() || node.size() == 0 || node.size() > 16) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "清单密钥数量无效");
        }
        Map<String, Key> keys = new LinkedHashMap<>();
        int active = 0;
        for (JsonNode item : node) {
            if (!item.isObject()) {
                throw new H2Exception(H2Exception.Kind.MALFORMED, "清单密钥不是对象");
            }
            requireFields(item, KEY_FIELDS);
            String kid = text(item, "kid");
            if (!kid.matches("[A-Za-z0-9._-]{1,64}") || keys.containsKey(kid)) {
                throw new H2Exception(H2Exception.Kind.MALFORMED, "清单 kid 无效或重复");
            }
            SuiteId suite = suite(text(item, "suite"));
            if (!suite.keyFormat().equals(text(item, "keyFormat"))) {
                throw new H2Exception(H2Exception.Kind.MALFORMED, "套件和公钥格式不匹配");
            }
            byte[] publicKey = Base64Url.decode(text(item, "publicKey"));
            checkPublicKey(suite, publicKey);
            String status = text(item, "status");
            if ("active".equals(status)) {
                active++;
                if (!kid.equals(activeKid)) {
                    throw new H2Exception(H2Exception.Kind.MALFORMED, "活动密钥和 activeKid 不一致");
                }
            } else if (!"accept".equals(status)) {
                throw new H2Exception(H2Exception.Kind.MALFORMED, "密钥状态无效");
            }
            keys.put(kid, new Key(kid, suite, publicKey, status));
        }
        if (active != 1 || !keys.containsKey(activeKid) || !"active".equals(keys.get(activeKid).status())) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "活动密钥不是恰好一把");
        }
        return Map.copyOf(keys);
    }

    private static void checkPublicKey(SuiteId suite, byte[] publicKey) {
        if (suite == SuiteId.SM2_SM4GCM) {
            Sm2Envelope.checkPublic(publicKey);
            return;
        }
        try {
            PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(publicKey));
            if (!(key instanceof RSAPublicKey rsa) || rsa.getModulus().bitLength() != 2048) {
                throw new H2Exception(H2Exception.Kind.MALFORMED, "RSA 公钥不是 2048 位");
            }
        } catch (GeneralSecurityException ex) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "RSA 公钥无法解析", ex);
        }
    }

    private static SuiteId suite(String name) {
        try {
            return SuiteId.byName(name);
        } catch (H2Exception ex) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "未知套件");
        }
    }

    private static JsonNode readObject(byte[] payload) {
        ObjectMapper mapper = new ObjectMapper();
        mapper.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        try (JsonParser parser = mapper.createParser(payload)) {
            JsonNode node = mapper.readTree(parser);
            if (parser.nextToken() != null || node == null || !node.isObject()) {
                throw new H2Exception(H2Exception.Kind.MALFORMED, "清单 payload 不是单个 JSON 对象");
            }
            return node;
        } catch (H2Exception ex) {
            throw ex;
        } catch (Exception ex) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "清单 payload 无法解析", ex);
        }
    }

    private static void requireFields(JsonNode node, Set<String> allowed) {
        Iterator<String> names = node.fieldNames();
        List<String> seen = new ArrayList<>();
        while (names.hasNext()) {
            String name = names.next();
            if (!allowed.contains(name)) {
                throw new H2Exception(H2Exception.Kind.MALFORMED, "清单含未约定字段");
            }
            seen.add(name);
        }
        if (seen.size() != allowed.size()) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "清单字段不全");
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isEmpty()) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "清单字段不是文本");
        }
        return value.asText();
    }

    private static long integral(JsonNode node, String field) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong()) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, field + " 不是整数");
        }
        return node.longValue();
    }

    public record Key(String kid, SuiteId suite, byte[] publicKey, String status) {
    }
}
