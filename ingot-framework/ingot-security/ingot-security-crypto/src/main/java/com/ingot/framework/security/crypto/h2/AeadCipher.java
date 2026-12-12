package com.ingot.framework.security.crypto.h2;

import java.security.GeneralSecurityException;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 线上正文是 12 字节 IV、密文和 16 字节标签。
 */
public final class AeadCipher {

    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;

    private AeadCipher() {
    }

    public static byte[] seal(SuiteId suite, byte[] key, byte[] iv, byte[] aad, byte[] plaintext) {
        byte[] body = transform(suite, Cipher.ENCRYPT_MODE, key, iv, aad, plaintext);
        return Canonical.concat(iv, body);
    }

    public static byte[] open(SuiteId suite, byte[] key, byte[] aad, byte[] wire) {
        if (wire == null || wire.length < IV_LENGTH + (TAG_BITS / 8)) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "密文过短");
        }
        byte[] iv = new byte[IV_LENGTH];
        System.arraycopy(wire, 0, iv, 0, IV_LENGTH);
        byte[] body = new byte[wire.length - IV_LENGTH];
        System.arraycopy(wire, IV_LENGTH, body, 0, body.length);
        return transform(suite, Cipher.DECRYPT_MODE, key, iv, aad, body);
    }

    private static byte[] transform(SuiteId suite, int mode, byte[] key, byte[] iv, byte[] aad, byte[] input) {
        if (iv == null || iv.length != IV_LENGTH) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "IV 必须是 12 字节");
        }
        if (key == null || key.length != suite.contentKeyLength()) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "内容密钥长度与套件不符");
        }
        Providers.ensure();
        try {
            String transformation = suite == SuiteId.SM2_SM4GCM ? "SM4/GCM/NoPadding" : "AES/GCM/NoPadding";
            String algorithm = suite == SuiteId.SM2_SM4GCM ? "SM4" : "AES";
            Cipher cipher = suite == SuiteId.SM2_SM4GCM
                    ? Cipher.getInstance(transformation, Providers.BC)
                    : Cipher.getInstance(transformation);
            cipher.init(mode, new SecretKeySpec(key, algorithm), new GCMParameterSpec(TAG_BITS, iv));
            if (aad != null && aad.length > 0) {
                cipher.updateAAD(aad);
            }
            return cipher.doFinal(input);
        } catch (GeneralSecurityException ex) {
            H2Exception.Kind kind = mode == Cipher.DECRYPT_MODE
                    ? H2Exception.Kind.INTEGRITY
                    : H2Exception.Kind.MALFORMED;
            throw new H2Exception(kind, "认证加密失败", ex);
        }
    }
}
