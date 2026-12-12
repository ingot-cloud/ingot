package com.ingot.framework.security.crypto.h2;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;

import com.ingot.framework.security.crypto.InCryptoProperties;

/**
 * 测试用的已签名清单。根私钥只活在这次测试进程里。
 */
public final class H2TestMaterial {

    public final InCryptoProperties properties = new InCryptoProperties();
    public final KeyPair root;
    public final byte[] sm2Scalar;
    public final byte[] sm2Public;

    private H2TestMaterial(KeyPair root, byte[] sm2Scalar, byte[] sm2Public) {
        this.root = root;
        this.sm2Scalar = sm2Scalar;
        this.sm2Public = sm2Public;
    }

    public static H2TestMaterial sm2(long nowSeconds) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            byte[] scalar = new byte[32];
            scalar[0] = 0x01;
            scalar[31] = 0x02;
            byte[] point = Sm2Envelope.publicFromPrivate(scalar);
            H2TestMaterial material = new H2TestMaterial(generator.generateKeyPair(), scalar, point);
            material.properties.getHybrid().getTrustedRoots().add(Base64.getEncoder().encodeToString(material.root.getPublic().getEncoded()));
            material.properties.getHybrid().setActiveKid("k-test");
            InCryptoProperties.KeyPair pair = new InCryptoProperties.KeyPair();
            pair.setSuite(SuiteId.SM2_SM4GCM.wireName());
            pair.setPublicKey(Base64.getEncoder().encodeToString(point));
            pair.setPrivateKey(Base64.getEncoder().encodeToString(scalar));
            material.properties.getHybrid().getKeyPairs().put("k-test", pair);
            material.sign(1, nowSeconds - 60, nowSeconds - 60, nowSeconds + 3600);
            return material;
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    public void sign(long generation, long issuedAt, long notBefore, long expiresAt) {
        String payload = payload("k-test", SuiteId.SM2_SM4GCM, Base64Url.encode(sm2Public), "active",
                generation, issuedAt, notBefore, expiresAt);
        properties.getHybrid().setKeySet(CompactJws.sign(root.getPrivate(), payload.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    public String[] propertyValues() {
        InCryptoProperties.Hybrid hybrid = properties.getHybrid();
        InCryptoProperties.KeyPair pair = hybrid.getKeyPairs().get("k-test");
        return new String[]{
                "ingot.security.crypto.hybrid.active-kid=" + hybrid.getActiveKid(),
                "ingot.security.crypto.hybrid.key-set=" + hybrid.getKeySet(),
                "ingot.security.crypto.hybrid.trusted-roots[0]=" + hybrid.getTrustedRoots().get(0),
                "ingot.security.crypto.hybrid.key-pairs.k-test.suite=" + pair.getSuite(),
                "ingot.security.crypto.hybrid.key-pairs.k-test.public-key=" + pair.getPublicKey(),
                "ingot.security.crypto.hybrid.key-pairs.k-test.private-key=" + pair.getPrivateKey()
        };
    }

    public static String payload(String kid, SuiteId suite, String publicKey, String status,
                                  long generation, long issuedAt, long notBefore, long expiresAt) {
        return "{\"version\":1,\"purpose\":\"transport-crypto\",\"audience\":\"shared\",\"generation\":"
                + generation + ",\"issuedAt\":" + issuedAt + ",\"notBefore\":" + notBefore
                + ",\"expiresAt\":" + expiresAt + ",\"activeKid\":\"" + kid
                + "\",\"keys\":[{\"kid\":\"" + kid + "\",\"suite\":\"" + suite.wireName()
                + "\",\"keyFormat\":\"" + suite.keyFormat() + "\",\"publicKey\":\"" + publicKey
                + "\",\"status\":\"" + status + "\"}]}";
    }
}
