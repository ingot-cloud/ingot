package com.ingot.framework.security.crypto.h2;

import com.ingot.framework.commons.utils.SecretPolicy;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.ingot.framework.security.crypto.InCryptoProperties;

/**
 * 一份已经验签、并且和本地私钥配对过的密钥快照。多出来的本地私钥不会进入这份快照。
 */
public final class H2KeySnapshot {

    private final long generation;
    private final long expiresAt;
    private final byte[] payload;
    private final String wire;
    private final String activeKid;
    private final Map<String, Entry> entries;

    private H2KeySnapshot(KeySetManifest manifest, String wire, Map<String, Entry> entries) {
        this.generation = manifest.generation();
        this.expiresAt = manifest.expiresAt();
        this.payload = manifest.payload();
        this.wire = wire;
        this.activeKid = manifest.activeKid();
        this.entries = entries;
    }

    long expiresAt() {
        return expiresAt;
    }

    public long generation() {
        return generation;
    }

    public byte[] payload() {
        return payload.clone();
    }

    public String wire() {
        return wire;
    }

    public String activeKid() {
        return activeKid;
    }

    public boolean contains(String kid) {
        return entries.containsKey(kid) && SecretPolicy.allows(SecretPolicy.TRANSPORT, kid);
    }

    public SuiteId suiteOf(String kid) {
        Entry entry = contains(kid) ? entries.get(kid) : null;
        if (entry == null) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "未知 kid");
        }
        return entry.suite();
    }

    public byte[] unwrap(String kid, byte[] wrappedKey) {
        Entry entry = contains(kid) ? entries.get(kid) : null;
        if (entry == null) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "未知 kid");
        }
        if (entry.suite() == SuiteId.RSA_AES256GCM) {
            return RsaOaep.unwrap(entry.rsaPrivateKey(), wrappedKey);
        }
        return Sm2Envelope.unwrap(entry.sm2Scalar(), wrappedKey);
    }

    public static H2KeySnapshot load(InCryptoProperties properties, List<PublicKey> roots, long nowSeconds) {
        InCryptoProperties.Hybrid hybrid = properties.getHybrid();
        if (H2KeyMaterial.RETIRED_KIDS.contains(hybrid.getActiveKid())) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "活动 kid 已停用");
        }
        KeySetManifest manifest = KeySetManifest.verify(hybrid.getKeySet(), roots, nowSeconds);
        if (!manifest.activeKid().equals(hybrid.getActiveKid())) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "配置的活动 kid 和清单不一致");
        }
        Map<String, Entry> entries = new LinkedHashMap<>();
        for (KeySetManifest.Key key : manifest.keys().values()) {
            if (H2KeyMaterial.RETIRED_KIDS.contains(key.kid())) {
                throw new H2Exception(H2Exception.Kind.UNWRAP, "清单包含已停用 kid");
            }
            InCryptoProperties.KeyPair pair = hybrid.getKeyPairs().get(key.kid());
            if (pair == null || isBlank(pair.getPrivateKey()) || isBlank(pair.getPublicKey())) {
                throw new H2Exception(H2Exception.Kind.UNWRAP, "清单密钥缺少本地配对");
            }
            if (!key.suite().wireName().equals(pair.getSuite())) {
                throw new H2Exception(H2Exception.Kind.MALFORMED, "本地套件和清单不一致");
            }
            byte[] configuredPublic = standardBase64(pair.getPublicKey());
            if (!Arrays.equals(configuredPublic, key.publicKey())) {
                throw new H2Exception(H2Exception.Kind.UNWRAP, "清单公钥和本地公钥不一致");
            }
            entries.put(key.kid(), entry(key.suite(), configuredPublic, standardBase64(pair.getPrivateKey())));
        }
        return new H2KeySnapshot(manifest, hybrid.getKeySet(), Map.copyOf(entries));
    }

    public static List<PublicKey> roots(List<String> encoded) {
        if (encoded == null || encoded.isEmpty()) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "没有配置根公钥");
        }
        try {
            KeyFactory factory = KeyFactory.getInstance("EC");
            return encoded.stream().map(value -> {
                try {
                    return factory.generatePublic(new X509EncodedKeySpec(standardBase64(value)));
                } catch (GeneralSecurityException ex) {
                    throw new H2Exception(H2Exception.Kind.MALFORMED, "根公钥无法解析", ex);
                }
            }).toList();
        } catch (GeneralSecurityException ex) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "根公钥无法解析", ex);
        }
    }

    private static Entry entry(SuiteId suite, byte[] publicKey, byte[] privateKey) {
        if (suite == SuiteId.SM2_SM4GCM) {
            byte[] derived = Sm2Envelope.publicFromPrivate(privateKey);
            if (!Arrays.equals(derived, publicKey)) {
                throw new H2Exception(H2Exception.Kind.UNWRAP, "SM2 公私钥不配对");
            }
            return new Entry(suite, null, privateKey);
        }
        try {
            KeyFactory factory = KeyFactory.getInstance("RSA");
            RSAPublicKey rsaPublic = (RSAPublicKey) factory.generatePublic(new X509EncodedKeySpec(publicKey));
            PrivateKey parsed = factory.generatePrivate(new PKCS8EncodedKeySpec(privateKey));
            if (!(parsed instanceof RSAPrivateCrtKey rsaPrivate)
                    || !rsaPublic.getModulus().equals(rsaPrivate.getModulus())
                    || !rsaPublic.getPublicExponent().equals(rsaPrivate.getPublicExponent())) {
                throw new H2Exception(H2Exception.Kind.UNWRAP, "RSA 公私钥不配对");
            }
            return new Entry(suite, parsed, null);
        } catch (GeneralSecurityException ex) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "RSA 私钥无法解析", ex);
        }
    }

    private static byte[] standardBase64(String value) {
        try {
            return Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException ex) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "密钥不是标准 Base64", ex);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private record Entry(SuiteId suite, PrivateKey rsaPrivateKey, byte[] sm2Scalar) {
    }
}
