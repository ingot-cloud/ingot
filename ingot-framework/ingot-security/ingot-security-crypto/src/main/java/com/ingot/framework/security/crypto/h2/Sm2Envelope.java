package com.ingot.framework.security.crypto.h2;

import java.math.BigInteger;
import java.security.SecureRandom;

import org.bouncycastle.crypto.engines.SM2Engine;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.params.ParametersWithRandom;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.asn1.gm.GMNamedCurves;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.math.ec.ECPoint;

/**
 * SM2 公钥加密，输出固定 113 字节的 C1C3C2。C1 含未压缩点前缀 04。
 */
public final class Sm2Envelope {

    private static final ECDomainParameters DOMAIN = domain();

    private Sm2Envelope() {
    }

    public static byte[] wrap(byte[] uncompressedPublicKey, byte[] cek, SecureRandom random) {
        if (cek == null || cek.length != SuiteId.SM2_SM4GCM.contentKeyLength()) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "国密套件的 CEK 必须是 16 字节");
        }
        ECPublicKeyParameters publicKey = publicKey(uncompressedPublicKey);
        try {
            SM2Engine engine = new SM2Engine(SM2Engine.Mode.C1C3C2);
            engine.init(true, new ParametersWithRandom(publicKey, random));
            byte[] wrapped = engine.processBlock(cek, 0, cek.length);
            if (wrapped.length != SuiteId.SM2_SM4GCM.wrappedKeyLength() || wrapped[0] != 0x04) {
                throw new H2Exception(H2Exception.Kind.UNWRAP, "SM2 包裹不是 113 字节的 C1C3C2");
            }
            return wrapped;
        } catch (InvalidCipherTextException ex) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "SM2 包裹失败", ex);
        }
    }

    public static byte[] unwrap(byte[] privateScalar, byte[] wrapped) {
        if (wrapped == null || wrapped.length != SuiteId.SM2_SM4GCM.wrappedKeyLength() || wrapped[0] != 0x04) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "SM2 包裹不是 113 字节的 C1C3C2");
        }
        try {
            SM2Engine engine = new SM2Engine(SM2Engine.Mode.C1C3C2);
            engine.init(false, privateKey(privateScalar));
            byte[] cek = engine.processBlock(wrapped, 0, wrapped.length);
            if (cek.length != SuiteId.SM2_SM4GCM.contentKeyLength()) {
                throw new H2Exception(H2Exception.Kind.UNWRAP, "解包后的 CEK 长度不是 16 字节");
            }
            return cek;
        } catch (InvalidCipherTextException ex) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "SM2 解包失败", ex);
        }
    }

    public static void checkPublic(byte[] uncompressedPublicKey) {
        publicKey(uncompressedPublicKey);
    }

    public static byte[] publicFromPrivate(byte[] privateScalar) {
        ECPoint point = DOMAIN.getG().multiply(new BigInteger(1, scalar(privateScalar))).normalize();
        byte[] encoded = point.getEncoded(false);
        if (encoded.length != 65 || encoded[0] != 0x04) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "SM2 公钥不是 65 字节未压缩点");
        }
        return encoded;
    }

    private static ECPublicKeyParameters publicKey(byte[] uncompressed) {
        if (uncompressed == null || uncompressed.length != 65 || uncompressed[0] != 0x04) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "SM2 公钥不是 65 字节未压缩点");
        }
        ECPoint point;
        try {
            point = DOMAIN.getCurve().decodePoint(uncompressed).normalize();
        } catch (RuntimeException ex) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "SM2 公钥无效", ex);
        }
        if (!point.isValid()) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "SM2 公钥不在曲线上");
        }
        return new ECPublicKeyParameters(point, DOMAIN);
    }

    private static ECPrivateKeyParameters privateKey(byte[] privateScalar) {
        BigInteger d = new BigInteger(1, scalar(privateScalar));
        if (d.signum() <= 0 || d.compareTo(DOMAIN.getN()) >= 0) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "SM2 私钥标量无效");
        }
        return new ECPrivateKeyParameters(d, DOMAIN);
    }

    private static byte[] scalar(byte[] privateScalar) {
        if (privateScalar == null || privateScalar.length != 32) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "SM2 私钥必须是 32 字节");
        }
        return privateScalar;
    }

    private static ECDomainParameters domain() {
        Providers.ensure();
        X9ECParameters parameters = GMNamedCurves.getByName("sm2p256v1");
        return new ECDomainParameters(parameters.getCurve(), parameters.getG(), parameters.getN(), parameters.getH());
    }
}
