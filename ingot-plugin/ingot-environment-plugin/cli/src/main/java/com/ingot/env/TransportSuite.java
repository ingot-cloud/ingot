package com.ingot.env;

import java.math.BigInteger;
import java.security.*;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.*;
import java.util.Arrays;
import java.util.Base64;

import org.bouncycastle.asn1.gm.GMNamedCurves;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.util.BigIntegers;

import static com.ingot.env.Formats.*;

/**
 * <p>根据初装模板的套件生成私钥，并从导入或生成的私钥推导清单公钥。</p>
 *
 * @author jy
 * @since 1.0.0
 */
enum TransportSuite {
    RSA_AES256GCM("SPKI_DER"),
    SM2_SM4GCM("SM2_UNCOMPRESSED");

    private static final int RSA_BITS = 2048, SM2_SCALAR_BYTES = 32;
    private static final X9ECParameters SM2 = GMNamedCurves.getByName("sm2p256v1");
    final String keyFormat;

    TransportSuite(String keyFormat) {
        this.keyFormat = keyFormat;
    }

    static TransportSuite parse(Object value) {
        try {
            return valueOf(String.valueOf(value));
        } catch (IllegalArgumentException e) {
            throw new Problem("请核对传输密钥 suite");
        }
    }

    byte[] generate(SecureRandom random) throws GeneralSecurityException {
        if (this == SM2_SM4GCM) {
            var scalar = BigIntegers.createRandomInRange(BigInteger.ONE, SM2.getN().subtract(BigInteger.ONE), random);
            return BigIntegers.asUnsignedByteArray(SM2_SCALAR_BYTES, scalar);
        }
        var rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(RSA_BITS, random);
        return rsa.generateKeyPair().getPrivate().getEncoded();
    }

    String publicKey(String name, byte[] encoded) {
        if (this == RSA_AES256GCM) return rsaPublic(name, encoded);
        require(encoded.length == SM2_SCALAR_BYTES, name + " SM2 私钥长度错误");
        var scalar = new BigInteger(1, encoded);
        require(scalar.signum() > 0 && scalar.compareTo(SM2.getN()) < 0, name + " SM2 标量越界");
        byte[] point = SM2.getG().multiply(scalar).normalize().getEncoded(false);
        return Base64.getEncoder().encodeToString(point);
    }

    private static String rsaPublic(String name, byte[] encoded) {
        try {
            var factory = KeyFactory.getInstance("RSA");
            var key = (RSAPrivateCrtKey) factory.generatePrivate(new PKCS8EncodedKeySpec(encoded));
            var pub = factory.generatePublic(new RSAPublicKeySpec(key.getModulus(), key.getPublicExponent()));
            var p = key.getPrimeP();
            var q = key.getPrimeQ();
            var d = key.getPrivateExponent();
            var one = BigInteger.ONE;
            require(key.getModulus().bitLength() == RSA_BITS && Arrays.equals(encoded, key.getEncoded()) && p.multiply(q).equals(key.getModulus())
                    && d.mod(p.subtract(one)).equals(key.getPrimeExponentP())
                    && d.mod(q.subtract(one)).equals(key.getPrimeExponentQ())
                    && q.modInverse(p).equals(key.getCrtCoefficient()), name + " RSA 参数不匹配");
            var signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(key);
            byte[] proof = signature.sign();
            signature.initVerify(pub);
            require(signature.verify(proof), name + " RSA 配对失败");
            return Base64.getEncoder().encodeToString(pub.getEncoded());
        } catch (GeneralSecurityException | ClassCastException | ArithmeticException e) {
            throw new Problem(name + " 请核对 RSA PKCS8 材料");
        }
    }
}
