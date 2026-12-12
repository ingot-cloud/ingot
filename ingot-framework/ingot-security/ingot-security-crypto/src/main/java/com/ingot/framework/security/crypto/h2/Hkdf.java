package com.ingot.framework.security.crypto.h2;

import java.util.Arrays;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.bouncycastle.crypto.digests.SM3Digest;
import org.bouncycastle.crypto.macs.HMac;
import org.bouncycastle.crypto.params.KeyParameter;

/**
 * RFC 5869。salt 显式传入 32 个零字节，避免各端对“省略 salt”的理解不一致。
 */
public final class Hkdf {

    private Hkdf() {
    }

    public static byte[] derive(SuiteId suite, byte[] cek, String kid, byte[] nonce, String direction) {
        if (cek == null || cek.length != suite.contentKeyLength()) {
            throw new H2Exception(H2Exception.Kind.UNWRAP, "CEK 长度与套件不符");
        }
        if (nonce == null || nonce.length != 16) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "nonce 必须是 16 字节");
        }
        byte[] info = Canonical.concat(
                new byte[]{RequestContext.LAYOUT},
                Canonical.lp(Canonical.ascii(RequestContext.VERSION)),
                Canonical.lp(Canonical.ascii(suite.wireName())),
                Canonical.lp(Canonical.ascii(kid)),
                Canonical.lp(nonce),
                Canonical.lp(Canonical.ascii(direction)));
        byte[] salt = new byte[32];
        byte[] prk = hmac(suite, salt, cek);
        byte[] okm = expand(suite, prk, info, suite.contentKeyLength());
        return okm;
    }

    private static byte[] expand(SuiteId suite, byte[] prk, byte[] info, int length) {
        byte[] previous = new byte[0];
        byte[] out = new byte[length];
        int offset = 0;
        int counter = 1;
        while (offset < length) {
            byte[] block = hmac(suite, prk, Canonical.concat(previous, info, new byte[]{(byte) counter}));
            int take = Math.min(block.length, length - offset);
            System.arraycopy(block, 0, out, offset, take);
            offset += take;
            previous = block;
            counter++;
        }
        return out;
    }

    private static byte[] hmac(SuiteId suite, byte[] key, byte[] data) {
        Providers.ensure();
        if (suite.hashKind() == SuiteId.HashKind.SHA256) {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(key, "HmacSHA256"));
                return mac.doFinal(data);
            } catch (Exception ex) {
                throw new H2Exception(H2Exception.Kind.INTEGRITY, "HKDF 失败", ex);
            }
        }
        HMac mac = new HMac(new SM3Digest());
        mac.init(new KeyParameter(key));
        mac.update(data, 0, data.length);
        byte[] out = new byte[mac.getMacSize()];
        mac.doFinal(out, 0);
        return out;
    }

    static byte[] copy(byte[] value) {
        return Arrays.copyOf(value, value.length);
    }
}
