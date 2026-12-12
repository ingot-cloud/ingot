package com.ingot.framework.security.crypto.h2;

import java.security.MessageDigest;
import java.security.Security;

import org.bouncycastle.crypto.digests.SM3Digest;
import org.bouncycastle.jce.provider.BouncyCastleProvider;

final class Providers {

    static final String BC = "BC";

    static {
        if (Security.getProvider(BC) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    private Providers() {
    }

    static void ensure() {
        // 触发静态初始化。
    }
}

/**
 * 套件对应的摘要。RSA 套件用 SHA-256，国密套件用 SM3。
 */
public final class Hashing {

    private Hashing() {
    }

    public static byte[] digest(SuiteId suite, byte[] input) {
        Providers.ensure();
        if (suite.hashKind() == SuiteId.HashKind.SHA256) {
            try {
                return MessageDigest.getInstance("SHA-256").digest(input);
            } catch (Exception ex) {
                throw new H2Exception(H2Exception.Kind.INTEGRITY, "SHA-256 不可用", ex);
            }
        }
        SM3Digest digest = new SM3Digest();
        digest.update(input, 0, input.length);
        byte[] out = new byte[digest.getDigestSize()];
        digest.doFinal(out, 0);
        return out;
    }
}
