package com.ingot.env;

import java.nio.charset.StandardCharsets;
import java.security.*;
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
    static final String ROOT_KEYS = "h2_roots";
    private static final String RING_VERSIONS = "ledger_versions", PAIR_VERSIONS = "hybrid_versions";
    private static final String PLACE = "REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION";
    private static final String WIRE = "h2_wire", ROOT_PUBLIC = "h2_root_public", PUBLICS = "h2_public";
    private static final String GENERATION = "generation", ISSUED = "issuedAt", EXPIRES = "expiresAt";
    private static final long DAY = 86400L, SKEW = 60L, RENEW_INTERVAL = 14 * DAY, WARNING = 7 * DAY;
    private static final String GENERATED = "generated", TEMPLATE = "template_public";
    // 仓库三个环境初装快照的传输公钥摘要。其他实值视为已有实例材料。
    private static final Map<String, String> INITIAL_PUBLIC = Map.of(
            "k-h2-dev", "e315789740f7ebb4698abf16ed7e43654aaea26255e8ce291e24e5d43e48cafd",
            "k-h2-test", "f91fcefecc9e9e94b5ad0b0b3161244150b8e263c7a27898273dffeaadeb34c1",
            "k-h2-prod", "9912f2b67a8e35f8c4e2ca4955aa0c44a68ad1e99bb40c4c248acafc088a11dd");
    private static final int KEY_BYTES = 32;
    private static final Base64.Encoder B64 = Base64.getEncoder();

    static String identity(Map<String, Object> material) {
        var fields = new TreeMap<>(material);
        fields.keySet().retainAll(Set.of("env", INCARNATION, KEYS, RING_VERSIONS, PAIR_VERSIONS, AUDIT, "managedAuditUser"));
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
        var suites = new HashMap<String, TransportSuite>();
        c.pairs.forEach((kid, name) -> suites.put(name, c.suites.get(kid)));
        var keys = new TreeMap<String, String>();
        for (String name : c.keys) {
            byte[] data;
            if (suites.containsKey(name)) data = suites.get(name).generate(random);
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
        if (!Collections.disjoint(c.pairs.values(), expected)) TransportManifest.verify(c, c.hybrid);
        c.pairs.forEach((kid, name) -> {
            if (expected.contains(name))
                require(c.suites.get(kid).publicKey(name, decode(name, row.get(name))).equals(publicValue(c, kid)),
                        name + " 与公钥不匹配");
        });
    }

    // 新实例只替换模板的准确占位。导入快照必须保留原身份，未启用回执的旧占位可以继续使用。
    static void checkRetentionBinding(Contract c, String id, boolean initializing) {
        String path = RETENTION + "." + AUTH_INCARNATION;
        String peer = c.effective(IAM, path, "");
        require(c.effective(AUTH, RETENTION + ".outbox-batches", "1").matches("[1-9]|10"),
                "请核对 auth retention.outbox-batches");
        boolean receiver = retentionFlag(c, IAM, "confirmation-enabled");
        boolean proof = retentionFlag(c, AUTH, "proof-writes-enabled");
        retentionFlag(c, IAM, "proof-writes-enabled");
        if (retentionFlag(c, AUTH, "confirmation-enabled")) {
            require(receiver && proof, "启用 Auth 确认需同时开启投递证明和 IAM 接收");
        }
        boolean matches = PLACE.equals(peer) ? initializing || !receiver : id.equals(peer);
        require(matches && peer.equals(at(c.docs.get(IAM_FILE), path)), "请核对 IAM retention.auth-incarnation 与 Auth 账本实例");
        if (!PLACE.equals(peer)) checkId(peer);
    }

    private static boolean retentionFlag(Contract c, String service, String name) {
        String value = c.effective(service, RETENTION + "." + name, "false");
        require("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value), "请核对 " + service + " retention." + name);
        return Boolean.parseBoolean(value);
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
        boolean initializing = PLACE.equals(c.ledger.get(INCARNATION)) && (fresh || provision);
        require(id.equals(c.ledger.get(INCARNATION)) || initializing, "快照与账本实例不一致");
        checkRetentionBinding(c, id, initializing);
        if (initializing) {
            output.put(AUTH_FILE, replace(c.text.get(AUTH_FILE), Map.of(List.of("ingot", "security", "ledger", INCARNATION), id)));
            if (PLACE.equals(at(c.docs.get(IAM_FILE), RETENTION + "." + AUTH_INCARNATION))) {
                output.put(IAM_FILE, replace(c.text.get(IAM_FILE),
                        Map.of(List.of("ingot", "security", "retention", AUTH_INCARNATION), id)));
            }
        }
        var edits = new HashMap<List<String>, String>();
        var publics = new TreeMap<String, String>();
        c.pairs.forEach((kid, name) -> {
            String current = publicValue(c, kid);
            String actual = c.suites.get(kid).publicKey(name, decode(name, keys.get(name)));
            publics.put(kid, actual);
            if (actual.equals(current)) return;
            require((fresh && hash(current).equals(map(material.get(TEMPLATE)).get(kid)))
                    || (provision && "REPLACE_WITH_PUBLIC_KEY".equals(current)), name + " 与已有公钥不匹配");
            edits.put(List.of("ingot", "security", "crypto", "hybrid", PAIRS, kid, PUBLIC_KEY), actual);
        });
        if (!edits.isEmpty()) {
            Signed signed = reuseOrSign(material, c, publics);
            edits.put(List.of("ingot", "security", "crypto", "hybrid", KEY_SET), signed.wire());
            edits.put(List.of("ingot", "security", "crypto", "hybrid", TRUSTED_ROOTS, "0"), signed.roots().get(0));
            edits.put(List.of("ingot", "security", "crypto", "hybrid", TRUSTED_ROOTS, "1"), signed.roots().get(1));
            output.put(CRYPTO_FILE, replace(c.text.get(CRYPTO_FILE), edits));
        }
        var rendered = yaml(output.get(CRYPTO_FILE), CRYPTO_FILE);
        TransportManifest.verify(c, map(at(rendered, HYBRID)));
        return output;
    }

    /**
     * <p>初装清单及两份签发材料。只将清单和公钥写入 Nacos 快照。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    private record Signed(String wire, List<String> roots, List<String> privateRoots) {
    }

    /** 同一把传输公钥重复准备时复用已签清单，避免检查阶段每次得到不同签名。 */
    private static Signed reuseOrSign(Map<String, Object> material, Contract c, Map<String, String> publics) {
        if (publics.equals(material.get(PUBLICS)) && material.get(WIRE) instanceof String wire
                && material.get(ROOT_PUBLIC) instanceof List<?> roots
                && material.get(ROOT_KEYS) instanceof List<?> privateRoots
                && roots.size() == 2 && privateRoots.size() == 2) {
            return new Signed(wire, List.of(String.valueOf(roots.get(0)), String.valueOf(roots.get(1))),
                    List.of(String.valueOf(privateRoots.get(0)), String.valueOf(privateRoots.get(1))));
        }
        require(Collections.disjoint(material.keySet(), Set.of(PUBLICS, WIRE, ROOT_PUBLIC, ROOT_KEYS)),
                "已有清单材料不完整或公钥变化，请恢复匹配材料");
        Signed signed = signManifest(c, publics);
        material.put(PUBLICS, new TreeMap<>(publics));
        material.put(WIRE, signed.wire());
        material.put(ROOT_PUBLIC, signed.roots());
        material.put(ROOT_KEYS, signed.privateRoots());
        return signed;
    }

    /** 给新生成的传输公钥另签一份清单。根私钥只留在调用方的材料里，不写进配置。 */
    private static Signed signManifest(Contract c, Map<String, String> publics) {
        try {
            var generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec(TransportManifest.CURVE));
            var first = generator.generateKeyPair();
            var second = generator.generateKeyPair();
            long notBefore = System.currentTimeMillis() / 1000 - 60;
            String active = (String) c.hybrid.get(ACTIVE_KID);
            var entries = publics.entrySet().stream()
                    .map(entry -> TransportManifest.entry(c, entry.getKey(), entry.getValue())).toList();
            byte[] payload = dump(Map.of("version", 1, "purpose", TransportManifest.PURPOSE, "audience", TransportManifest.AUDIENCE,
                    "generation", 1, "issuedAt", notBefore, "notBefore", notBefore,
                    "expiresAt", notBefore + 14L * 24 * 3600, "activeKid", active, "keys", entries))
                    .strip().getBytes(StandardCharsets.UTF_8);
            String wire = jws(first.getPrivate(), payload) + "\n" + jws(second.getPrivate(), payload);
            return new Signed(wire, List.of(B64.encodeToString(first.getPublic().getEncoded()),
                    B64.encodeToString(second.getPublic().getEncoded())),
                    List.of(B64.encodeToString(first.getPrivate().getEncoded()),
                            B64.encodeToString(second.getPrivate().getEncoded())));
        } catch (GeneralSecurityException ex) {
            throw new Problem("清单签名失败");
        }
    }

    /** 只延长已核对的独立 DEV 清单。原签名、公钥、用途及原根须全部匹配。 */
    static boolean renew(Contract c, Map<String, Object> material, String snapshot, boolean force) {
        require(DEV.equals(c.env) && Boolean.TRUE.equals(material.get(GENERATED)) && snapshot != null,
                "仅允许独立 DEV 使用原签发根续签");
        var hybrid = map(at(yaml(snapshot, CRYPTO_FILE), HYBRID));
        require(Objects.equals(hybrid.get(KEY_SET), material.get(WIRE))
                && Objects.equals(hybrid.get(TRUSTED_ROOTS), material.get(ROOT_PUBLIC)), "清单来源与本机签发记录不一致");
        require(((String) hybrid.get(KEY_SET)).split("\n", -1).length == 2, "独立 DEV 需保留两份原签名");
        var prior = TransportManifest.verify(c, hybrid, true);
        long now = java.time.Instant.now().getEpochSecond();
        long end = ((Number) prior.get(EXPIRES)).longValue();
        long issued = ((Number) prior.get(ISSUED)).longValue();
        if (!force && end - now > WARNING && now - issued < RENEW_INTERVAL) return false;
        long generation = ((Number) prior.get(GENERATION)).longValue() + 1;
        var next = new TreeMap<>(prior);
        next.put(GENERATION, generation);
        next.put(ISSUED, now - SKEW);
        next.put("notBefore", now - SKEW);
        next.put(EXPIRES, now - SKEW + 30 * DAY);
        byte[] payload = dump(next).strip().getBytes(StandardCharsets.UTF_8);
        try {
            var factory = KeyFactory.getInstance("EC");
            var signatures = new ArrayList<String>();
            for (Object encoded : (List<?>) material.get(ROOT_KEYS)) {
                var key = factory.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode((String) encoded)));
                signatures.add(jws(key, payload));
            }
            require(signatures.size() == 2, "缺少独立 DEV 签发根");
            String wire = String.join("\n", signatures);
            hybrid.put(KEY_SET, wire);
            TransportManifest.verify(c, hybrid);
            material.put(WIRE, wire);
            return true;
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new Problem("签发根不可用，请检查原始备份");
        }
    }

    private static String jws(PrivateKey key, byte[] payload) throws GeneralSecurityException {
        String header = TransportManifest.HEADER;
        String encoded = url(payload);
        var signature = Signature.getInstance(TransportManifest.SIGNATURE);
        signature.initSign(key);
        signature.update((header + "." + encoded).getBytes(StandardCharsets.UTF_8));
        return header + "." + encoded + "." + url(signature.sign());
    }

    private static String url(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }
}
