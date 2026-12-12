package com.ingot.framework.security.crypto.h2;

import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

/**
 * RSA-OAEP-256。模数固定 2048 位，包裹结果必须是 256 字节，CEK 必须是 32 字节。
 */
public final class RsaOaep {

    private static final OAEPParameterSpec OAEP = new OAEPParameterSpec(
            "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);

    private RsaOaep() {
    }

    public static byte[] wrap(PublicKey publicKey, byte[] cek, SecureRandom random) {
        if (cek == null || cek.length != SuiteId.RSA_AES256GCM.contentKeyLength()) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "RSA 套件的 CEK 必须是 32 字节");
        }
        try {
            Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
            cipher.init(Cipher.ENCRYPT_MODE, publicKey, OAEP, random);
            byte[] wrapped = cipher.doFinal(cek);
            if (wrapped.length != SuiteId.RSA_AES256GCM.wrappedKeyLength()) {
                throw new H2Exception(H2Exception.Kind.UNWRAP, "RSA 包裹长度不是 256 字节");
            }
            return wrapped;
        } catch (GeneralSecurityException ex) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "RSA 包裹失败", ex);
        }
    }

    public static byte[] unwrap(PrivateKey privateKey, byte[] wrapped) {
        if (wrapped == null || wrapped.length != SuiteId.RSA_AES256GCM.wrappedKeyLength()) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "RSA 包裹长度不是 256 字节");
        }
        try {
            Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
            cipher.init(Cipher.DECRYPT_MODE, privateKey, OAEP);
            byte[] cek = cipher.doFinal(wrapped);
            if (cek == null || cek.length != SuiteId.RSA_AES256GCM.contentKeyLength()) {
                throw new H2Exception(H2Exception.Kind.UNWRAP, "解包后的 CEK 长度不是 32 字节");
            }
            return cek;
        } catch (GeneralSecurityException ex) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "RSA 解包失败", ex);
        }
    }
}
