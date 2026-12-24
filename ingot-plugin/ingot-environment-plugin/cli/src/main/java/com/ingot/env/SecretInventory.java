package com.ingot.env;

import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.*;

import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.util.PrivateKeyFactory;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Formats.*;

/**
 * <p>从通过本地一致性检查的服务分发结果生成脱敏清单。外部凭据单列复核，不推断线上生效状态。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class SecretInventory {
    private static final Set<String> CREDENTIALS = Set.of(
            "NACOS_USERNAME", "NACOS_PASSWORD", "REDIS_PASSWORD", "MYSQL_USERNAME", "MYSQL_PASSWORD",
            "FILE_ENTRY_AUTHORITY_HMAC_KEY", "FC1_KEY_STORE", "FC1_STORE_PASSWORD",
            "FC1_EDGE_SECRET", "FC1_IAM_INTENT_KEY", "FC1_MEMBER_INTENT_KEY",
            "FC1_IAM_REQUEST_KEY", "FC1_IAM_EVENT_KEY", "FC1_IAM_ARTIFACT_KEY", "FC1_IAM_RESOLVE_KEY",
            "FC1_MEMBER_REQUEST_KEY", "FC1_MEMBER_EVENT_KEY", "MINIO_ACCESS_KEY", "MINIO_SECRET_KEY", "DRUID_USERNAME", "DRUID_PASSWORD", "INITIAL_PASSWORD_FIXED_VALUE");
    private static final String ROOT_MISMATCH = "签发根不匹配";
    private static final String GENERATION = "generation", EXPIRES = "expiresAt";

    private SecretInventory() {}

    static String report(Contract c, Map<String, String> snapshot, Map<String, Object> material,
                         Map<String, Map<String, String>> rows, DevSettings settings,
                         Map<String, Object> fields) throws Exception {
        // 只投影白名单元数据，禁止序列化原始材料、配置、来源路径和口令摘要。
        require(c.ring.keySet().stream().allMatch(id -> id.matches("[A-Za-z0-9_-]{1,64}")), "请核对账本版本标识");
        var report = new TreeMap<String, Object>();
        report.put("scope", "prepared-files");
        report.put("environment", c.env);
        report.put(INCARNATION, material.get(INCARNATION));
        report.put("mode", settings.mode().name());
        var holders = new TreeMap<String, List<String>>();
        var names = new TreeSet<>(CREDENTIALS);
        names.addAll(c.keys);
        if (c.services.contains(AUDIT)) names.addAll(AuditEnvironment.CREDENTIALS);
        for (String name : names) {
            holders.put(name, c.services.stream().filter(s -> rows.get(s).containsKey(name)).toList());
        }
        report.put("holders", holders);
        var directions = new TreeMap<String, List<String>>();
        for (String s : SERVICES) {
            if (!AUTH.equals(s)) directions.put(caller(s), List.of(s, AUTH));
        }
        directions.put(mutation(IAM), List.of(IAM, AUTH));
        directions.put(mutation(AUTH), List.of(AUTH, IAM));
        report.put("hmacFromTo", directions);
        report.put("ledger", Map.of(CURRENT_KEY, c.ledger.get(CURRENT_KEY), RING, c.ring, "index-key", INDEX));
        report.put("h2", transport(c, snapshot, material));
        report.put(FieldKeyRings.REPORT, fields);
        var init = settings.initialize();
        report.put("initializationInputs", Map.of("nacosAdmin", !init.adminPassword().isBlank(),
                "platformPassword", !init.platformPassword().isBlank()));
        return dump(report);
    }

    private static Map<String, Object> transport(Contract c, Map<String, String> snapshot,
                                                  Map<String, Object> material) throws Exception {
        var hybrid = map(at(yaml(snapshot.get(CRYPTO_FILE), CRYPTO_FILE), HYBRID));
        var manifest = TransportManifest.verify(c, hybrid);
        var versions = new TreeMap<String, Object>();
        c.pairs.forEach((kid, variable) -> versions.put(kid, Map.of("variable", variable, SUITE, c.suites.get(kid).name())));
        var roots = (List<?>) hybrid.get(TRUSTED_ROOTS);
        var fingerprints = new ArrayList<String>();
        var decoder = Base64.getDecoder();
        var digest = MessageDigest.getInstance("SHA-256");
        boolean local = material.containsKey(Materials.ROOT_KEYS);
        var privateRoots = local ? (List<?>) material.get(Materials.ROOT_KEYS) : List.of();
        require(!local || privateRoots.size() == roots.size(), ROOT_MISMATCH);
        for (int i = 0; i < roots.size(); i++) {
            byte[] der = decoder.decode((String) roots.get(i));
            if (local) {
                // 只推导公钥核对备份可用性，不用根私钥签发新清单。
                var key = (ECPrivateKeyParameters) PrivateKeyFactory.createKey(decoder.decode((String) privateRoots.get(i)));
                var point = key.getParameters().getG().multiply(key.getD()).normalize();
                var spec = new X509EncodedKeySpec(der);
                var pub = (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(spec);
                require(pub.getW().getAffineX().equals(point.getAffineXCoord().toBigInteger())
                        && pub.getW().getAffineY().equals(point.getAffineYCoord().toBigInteger()), ROOT_MISMATCH);
            }
            fingerprints.add(HexFormat.of().formatHex(digest.digest(der)));
        }
        return Map.of(ACTIVE_KID, hybrid.get(ACTIVE_KID), PAIRS, versions,
                GENERATION, manifest.get(GENERATION), EXPIRES, Instant.ofEpochSecond(((Number) manifest.get(EXPIRES)).longValue()).toString(),
                "rootSpkiSha256", fingerprints, "signingRoots", local ? "local-verified" : "external-unverified");
    }
}
