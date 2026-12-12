package com.ingot.env;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.*;
import java.util.*;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Formats.*;

/**
 * <p>按用途核对环境材料，只为显式确认的新环境生成一次。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class Materials {
    static final String KEYS = "keys", SOURCE = "config_dir", DIGEST = "digest";
    private static final String RING_VERSIONS = "ledger_versions", PAIR_VERSIONS = "hybrid_versions";
    private static final String PLACE = "REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION";
    private static final String GENERATED = "generated", TEMPLATE = "template_public";
    // 仓库三个环境初装快照的传输公钥摘要。其他实值视为已有实例材料。
    private static final Map<String, String> INITIAL_PUBLIC = Map.of(
            "k-h2-dev", "e315789740f7ebb4698abf16ed7e43654aaea26255e8ce291e24e5d43e48cafd",
            "k-h2-test", "f91fcefecc9e9e94b5ad0b0b3161244150b8e263c7a27898273dffeaadeb34c1",
            "k-h2-prod", "9912f2b67a8e35f8c4e2ca4955aa0c44a68ad1e99bb40c4c248acafc088a11dd");
    private static final int KEY_BYTES = 32, RSA_BITS = 2048;
    private static final Base64.Encoder B64 = Base64.getEncoder();

    static String identity(Map<String, Object> material) {
        var fields = new TreeMap<>(material);
        fields.keySet().retainAll(Set.of("env", INCARNATION, KEYS, RING_VERSIONS, PAIR_VERSIONS));
        return hash(dump(fields));
    }

    static Map<String, Object> of(Contract c, String id, Map<String, String> keys) {
        return new TreeMap<>(Map.of("env", c.env, INCARNATION, id, KEYS, keys, GENERATED, false,
                RING_VERSIONS, c.ring, PAIR_VERSIONS, c.pairs, SOURCE, c.source.toString(), DIGEST, c.digest));
    }

    static Map<String, Object> generate(Contract c) throws GeneralSecurityException {
        require(c.source.equals(c.root.resolve("nacos").resolve(c.group)) && PLACE.equals(c.ledger.get(INCARNATION)),
                "只允许从本环境独立初装模板新建");
        for (String kid : c.pairs.keySet()) {
            String value = publicValue(c, kid);
            require("REPLACE_WITH_PUBLIC_KEY".equals(value) || hash(value).equals(INITIAL_PUBLIC.get(kid)),
                    "初装快照含已有公钥，请导入原材料");
        }
        var random = new SecureRandom();
        var rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(RSA_BITS, random);
        var keys = new TreeMap<String, String>();
        for (String name : c.keys) {
            byte[] data;
            if (c.pairs.containsValue(name)) data = rsa.generateKeyPair().getPrivate().getEncoded();
            else {
                data = new byte[KEY_BYTES];
                random.nextBytes(data);
            }
            keys.put(name, B64.encodeToString(data));
        }
        var result = of(c, UUID.randomUUID().toString().replace("-", ""), keys);
        result.put(GENERATED, true);
        var original = new TreeMap<String, String>();
        c.pairs.keySet().forEach(k -> original.put(k, hash(publicValue(c, k))));
        result.put(TEMPLATE, original);
        return result;
    }

    private static String publicValue(Contract c, String id) {
        return (String) map(map(c.hybrid.get(PAIRS)).get(id)).get(PUBLIC_KEY);
    }

    private static byte[] decode(String name, String value) {
        try {
            byte[] data = Base64.getDecoder().decode(value);
            require(B64.encodeToString(data).equals(value), name + " 请核对 Base64");
            return data;
        } catch (IllegalArgumentException e) {
            throw new Problem(name + " 请核对 Base64");
        }
    }

    private static String publicKey(String name, byte[] encoded) {
        try {
            var factory = KeyFactory.getInstance("RSA");
            var key = (RSAPrivateCrtKey) factory.generatePrivate(new PKCS8EncodedKeySpec(encoded));
            var pub = factory.generatePublic(new RSAPublicKeySpec(key.getModulus(), key.getPublicExponent()));
            var p = key.getPrimeP();
            var q = key.getPrimeQ();
            var d = key.getPrivateExponent();
            var one = java.math.BigInteger.ONE;
            require(Arrays.equals(encoded, key.getEncoded()) && p.multiply(q).equals(key.getModulus())
                    && d.mod(p.subtract(one)).equals(key.getPrimeExponentP())
                    && d.mod(q.subtract(one)).equals(key.getPrimeExponentQ())
                    && q.modInverse(p).equals(key.getCrtCoefficient()), name + " RSA 参数不匹配");
            var signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(key);
            byte[] proof = signature.sign();
            signature.initVerify(pub);
            require(signature.verify(proof), name + " RSA 配对失败");
            return B64.encodeToString(pub.getEncoded());
        } catch (GeneralSecurityException | ClassCastException | ArithmeticException e) {
            throw new Problem(name + " 请核对 RSA PKCS8 材料");
        }
    }

    static void checkKeys(Contract c, Map<String, String> keys, Set<String> expected) {
        var seen = new HashSet<String>();
        for (String name : expected) {
            String value = keys.get(name);
            require(value != null && !value.isBlank() && !PLACEHOLDER.matcher(value).find(), name + " 缺失或仍为占位");
            byte[] raw = decode(name, value);
            require(seen.add(value), "不同用途或版本不能复用密钥");
            if (!c.pairs.containsValue(name))
                require(name.startsWith(ENCRYPTION) || INDEX.equals(name) ? raw.length == KEY_BYTES : raw.length >= KEY_BYTES,
                        name + " 长度错误");
        }
    }

    static void checkId(String id) {
        require(id != null && id.matches("[A-Za-z0-9_-]{16,64}") && !PLACEHOLDER.matcher(id).find(), "请核对账本 incarnation");
    }

    static void checkProcessPairs(Contract c, Map<String, String> row, Set<String> expected) {
        checkKeys(c, row, expected);
        c.pairs.forEach((kid, name) -> {
            if (expected.contains(name))
                require(publicKey(name, decode(name, row.get(name))).equals(publicValue(c, kid)),
                        name + " 与公钥不匹配");
        });
    }

    static Map<String, String> render(Contract c, Map<String, Object> material) {
        String id = (String) material.get(INCARNATION);
        checkId(id);
        require(c.env.equals(material.get("env")), "材料环境不一致");
        require(c.ring.equals(material.get(RING_VERSIONS)) && c.pairs.equals(material.get(PAIR_VERSIONS)),
                "历史版本映射变化，请核对原材料");
        var keys = strings(material.get(KEYS));
        checkKeys(c, keys, c.keys);
        require(keys.keySet().equals(c.keys), "存在额外材料，请核对历史版本");
        boolean fresh = Boolean.TRUE.equals(material.get(GENERATED))
                && c.source.equals(c.root.resolve("nacos").resolve(c.group));
        boolean provision = Boolean.TRUE.equals(material.get("provision"));
        var output = new TreeMap<>(c.text);
        if (!id.equals(c.ledger.get(INCARNATION))) {
            require(PLACE.equals(c.ledger.get(INCARNATION)) && (fresh || provision), "快照与账本实例不一致");
            output.put(AUTH_FILE, replace(c.text.get(AUTH_FILE), Map.of(List.of("ingot", "security", "ledger", INCARNATION), id)));
        }
        var edits = new HashMap<List<String>, String>();
        var publics = new TreeMap<String, String>();
        c.pairs.forEach((kid, name) -> {
            String current = publicValue(c, kid);
            String actual = publicKey(name, decode(name, keys.get(name)));
            publics.put(kid, actual);
            if (actual.equals(current)) return;
            require((fresh && hash(current).equals(map(material.get(TEMPLATE)).get(kid)))
                    || (provision && "REPLACE_WITH_PUBLIC_KEY".equals(current)), name + " 与已有公钥不匹配");
            edits.put(List.of("ingot", "security", "crypto", "hybrid", PAIRS, kid, PUBLIC_KEY), actual);
        });
        if (!edits.isEmpty()) {
            Signed signed = reuseOrSign(material, String.valueOf(c.hybrid.get("active-kid")), publics);
            edits.put(List.of("ingot", "security", "crypto", "hybrid", "key-set"), signed.wire());
            edits.put(List.of("ingot", "security", "crypto", "hybrid", "trusted-roots", "0"), signed.roots().get(0));
            edits.put(List.of("ingot", "security", "crypto", "hybrid", "trusted-roots", "1"), signed.roots().get(1));
            output.put(CRYPTO_FILE, replace(c.text.get(CRYPTO_FILE), edits));
        }
        return output;
    }

    private record Signed(String wire, List<String> roots, List<String> privateRoots) {
    }

    /** 同一把传输公钥重复准备时复用已签清单，避免检查阶段每次得到不同签名。 */
    private static Signed reuseOrSign(Map<String, Object> material, String activeKid, Map<String, String> publics) {
        if (publics.equals(material.get("h2_public")) && material.get("h2_wire") instanceof String wire
                && material.get("h2_root_public") instanceof List<?> roots
                && material.get("h2_roots") instanceof List<?> privateRoots
                && roots.size() == 2 && privateRoots.size() == 2) {
            return new Signed(wire, List.of(String.valueOf(roots.get(0)), String.valueOf(roots.get(1))),
                    List.of(String.valueOf(privateRoots.get(0)), String.valueOf(privateRoots.get(1))));
        }
        Signed signed = signManifest(activeKid, publics);
        material.put("h2_public", new TreeMap<>(publics));
        material.put("h2_wire", signed.wire());
        material.put("h2_root_public", signed.roots());
        material.put("h2_roots", signed.privateRoots());
        return signed;
    }

    /** 给新生成的传输公钥另签一份清单。根私钥只留在调用方的材料里，不写进配置。 */
    private static Signed signManifest(String activeKid, Map<String, String> publics) {
        try {
            var generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            var first = generator.generateKeyPair();
            var second = generator.generateKeyPair();
            long notBefore = System.currentTimeMillis() / 1000 - 60;
            var body = new StringBuilder();
            for (var entry : publics.entrySet()) {
                if (!body.isEmpty()) body.append(',');
                String status = entry.getKey().equals(activeKid) ? "active" : "accept";
                String url = Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(Base64.getDecoder().decode(entry.getValue()));
                body.append("{\"kid\":\"").append(entry.getKey())
                        .append("\",\"suite\":\"RSA_AES256GCM\",\"keyFormat\":\"SPKI_DER\",\"publicKey\":\"")
                        .append(url).append("\",\"status\":\"").append(status).append("\"}");
            }
            String json = "{\"version\":1,\"purpose\":\"transport-crypto\",\"audience\":\"shared\",\"generation\":1,"
                    + "\"issuedAt\":" + notBefore + ",\"notBefore\":" + notBefore + ",\"expiresAt\":"
                    + (notBefore + 14L * 24 * 3600) + ",\"activeKid\":\"" + activeKid + "\",\"keys\":[" + body + "]}";
            byte[] payload = json.getBytes(StandardCharsets.UTF_8);
            String wire = jws(first.getPrivate(), payload) + "\n" + jws(second.getPrivate(), payload);
            return new Signed(wire, List.of(B64.encodeToString(first.getPublic().getEncoded()),
                    B64.encodeToString(second.getPublic().getEncoded())),
                    List.of(B64.encodeToString(first.getPrivate().getEncoded()),
                            B64.encodeToString(second.getPrivate().getEncoded())));
        } catch (GeneralSecurityException ex) {
            throw new Problem("清单签名失败");
        }
    }

    private static String jws(PrivateKey key, byte[] payload) throws GeneralSecurityException {
        String header = url("{\"alg\":\"ES256\",\"typ\":\"ingot-keyset\"}".getBytes(StandardCharsets.UTF_8));
        String encoded = url(payload);
        var signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(key);
        signature.update((header + "." + encoded).getBytes(StandardCharsets.UTF_8));
        return header + "." + encoded + "." + url(derToP1363(signature.sign()));
    }

    private static String url(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static byte[] derToP1363(byte[] der) {
        int offset = 2;
        if (der[offset] != 0x02) throw new Problem("清单签名失败");
        offset++;
        int rLength = der[offset++] & 0xff;
        byte[] r = Arrays.copyOfRange(der, offset, offset + rLength);
        offset += rLength;
        if (der[offset] != 0x02) throw new Problem("清单签名失败");
        offset++;
        int sLength = der[offset++] & 0xff;
        byte[] s = Arrays.copyOfRange(der, offset, offset + sLength);
        byte[] out = new byte[64];
        copyUnsigned(r, out, 0);
        copyUnsigned(s, out, 32);
        return out;
    }

    private static void copyUnsigned(byte[] value, byte[] dest, int destOffset) {
        byte[] trimmed = new BigInteger(1, value).toByteArray();
        int copyLength = Math.min(32, trimmed.length);
        System.arraycopy(trimmed, trimmed.length - copyLength, dest, destOffset + (32 - copyLength), copyLength);
    }
}
