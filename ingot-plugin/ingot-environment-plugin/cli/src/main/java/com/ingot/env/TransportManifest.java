package com.ingot.env;

import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.*;
import java.util.*;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Formats.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * <p>初装、重复准备和导入时校验最终快照，避免复用与当前套件或活动密钥不符的清单。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class TransportManifest {
    static final String SIGNATURE = "SHA256withECDSAinP1363Format", CURVE = "secp256r1";
    static final String PURPOSE = "transport-crypto", AUDIENCE = "shared";
    private static final long MAX_GENERATION = 9_007_199_254_740_991L, MAX_LIFETIME = 30L * 24 * 3600;
    private static final int SIGNATURE_BYTES = 64;
    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();
    static final String HEADER = URL.encodeToString("{\"alg\":\"ES256\",\"typ\":\"ingot-keyset\"}".getBytes(UTF_8));
    private static final String INVALID = "请核对传输清单签名、根公钥、有效期及密钥映射";

    static Map<String, String> entry(Contract c, String kid, String publicKey) {
        var suite = c.suites.get(kid);
        return Map.of("kid", kid, SUITE, suite.name(), "keyFormat", suite.keyFormat,
                "publicKey", URL.encodeToString(Base64.getDecoder().decode(publicKey)),
                "status", kid.equals(c.hybrid.get(ACTIVE_KID)) ? "active" : "accept");
    }

    static Map<String, Object> verify(Contract c, Map<String, Object> hybrid) {
        return verify(c, hybrid, false);
    }

    /** 仅本机原根续签允许检查过期的来源。服务和盘点始终严格检查有效期。 */
    static Map<String, Object> verify(Contract c, Map<String, Object> hybrid, boolean renewalSource) {
        try {
            var roots = new HashSet<PublicKey>();
            var factory = KeyFactory.getInstance("EC");
            var parameters = AlgorithmParameters.getInstance("EC");
            parameters.init(new ECGenParameterSpec(CURVE));
            var curve = parameters.getParameterSpec(ECParameterSpec.class).getCurve();
            require(hybrid.get(TRUSTED_ROOTS) instanceof List<?>, INVALID);
            for (Object root : (List<?>) hybrid.get(TRUSTED_ROOTS)) {
                require(root instanceof String, INVALID);
                var spec = new X509EncodedKeySpec(Base64.getDecoder().decode((String) root));
                var key = (ECPublicKey) factory.generatePublic(spec);
                require(curve.equals(key.getParams().getCurve()) && roots.add(key), INVALID);
            }
            String[] lines = String.valueOf(hybrid.get(KEY_SET)).split("\n", -1);
            require(lines.length <= 2, INVALID);
            String body = null;
            for (String line : lines) {
                String[] parts = line.split("\\.", -1);
                require(parts.length == 3 && HEADER.equals(parts[0]) && (body == null || body.equals(parts[1])), INVALID);
                body = parts[1];
                byte[] signature = decode(parts[2]);
                require(signature.length == SIGNATURE_BYTES, INVALID);
                var verifier = Signature.getInstance(SIGNATURE);
                PublicKey signer = null;
                for (var root : roots) {
                    verifier.initVerify(root);
                    verifier.update((HEADER + "." + body).getBytes(UTF_8));
                    if (verifier.verify(signature)) {
                        signer = root;
                        break;
                    }
                }
                require(roots.remove(signer), INVALID);
            }
            var doc = json(new String(decode(body), UTF_8));
            long now = System.currentTimeMillis() / 1000;
            long issued = integer(doc.get("issuedAt")), start = integer(doc.get("notBefore"));
            long end = integer(doc.get("expiresAt")), generation = integer(doc.get("generation"));
            require(doc.keySet().equals(Set.of("version", "purpose", "audience", "generation", "issuedAt",
                    "notBefore", "expiresAt", "activeKid", "keys")) && Integer.valueOf(1).equals(doc.get("version"))
                    && PURPOSE.equals(doc.get("purpose")) && AUDIENCE.equals(doc.get("audience"))
                    && generation >= 1 && generation <= MAX_GENERATION
                    && issued >= 0 && issued <= start && start <= now && start < end && (renewalSource || now < end) && end - start <= MAX_LIFETIME
                    && hybrid.get(ACTIVE_KID).equals(doc.get("activeKid")), INVALID);
            var pairs = map(hybrid.get(PAIRS));
            require(doc.get("keys") instanceof List<?> keys && keys.size() == pairs.size(), INVALID);
            for (Object item : (List<?>) doc.get("keys")) {
                var key = map(item);
                String kid = (String) key.get("kid");
                require(kid != null && pairs.containsKey(kid), INVALID);
                String pub = (String) map(pairs.remove(kid)).get(PUBLIC_KEY);
                require(entry(c, kid, pub).equals(key), INVALID);
            }
            return doc;
        } catch (GeneralSecurityException | IllegalArgumentException | ClassCastException e) {
            throw new Problem(INVALID);
        }
    }

    private static long integer(Object value) {
        require(value instanceof Integer || value instanceof Long, INVALID);
        return ((Number) value).longValue();
    }

    private static byte[] decode(String value) {
        byte[] bytes = Base64.getUrlDecoder().decode(value);
        require(URL.encodeToString(bytes).equals(value), INVALID);
        return bytes;
    }
}
