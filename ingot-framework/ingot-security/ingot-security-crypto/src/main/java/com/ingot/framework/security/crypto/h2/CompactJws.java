package com.ingot.framework.security.crypto.h2;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Arrays;

/**
 * 紧凑 JWS，头必须恰好是 ES256 和 ingot-keyset。签名是 R||S，各 32 字节。
 */
public final class CompactJws {

    public static final String HEADER_JSON = "{\"alg\":\"ES256\",\"typ\":\"ingot-keyset\"}";

    private CompactJws() {
    }

    public static String sign(PrivateKey privateKey, byte[] payload) {
        String header = Base64Url.encode(Canonical.ascii(HEADER_JSON));
        String body = Base64Url.encode(payload);
        byte[] input = Canonical.ascii(header + "." + body);
        try {
            Signature signature = Signature.getInstance("SHA256withECDSA");
            signature.initSign(privateKey);
            signature.update(input);
            String tail = Base64Url.encode(derToP1363(signature.sign()));
            return header + "." + body + "." + tail;
        } catch (GeneralSecurityException ex) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "清单签名失败", ex);
        }
    }

    public static byte[] verify(PublicKey publicKey, String compact) {
        String[] parts = compact.split("\\.", -1);
        if (parts.length != 3) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "JWS 段数不是 3");
        }
        byte[] header = Base64Url.decode(parts[0]);
        if (!Canonical.equal(header, Canonical.ascii(HEADER_JSON))) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "JWS 头不符合约定");
        }
        byte[] signature = Base64Url.decode(parts[2]);
        if (signature.length != 64) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "ES256 签名不是 64 字节");
        }
        byte[] payload = Base64Url.decode(parts[1]);
        byte[] input = Canonical.ascii(parts[0] + "." + parts[1]);
        try {
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(publicKey);
            verifier.update(input);
            if (!verifier.verify(p1363ToDer(signature))) {
                throw new H2Exception(H2Exception.Kind.INTEGRITY, "清单签名无效");
            }
            return payload;
        } catch (GeneralSecurityException ex) {
            throw new H2Exception(H2Exception.Kind.INTEGRITY, "清单验签失败", ex);
        }
    }

    static byte[] derToP1363(byte[] der) {
        int offset = 2;
        offset = skipTag(der, offset, 0x02);
        int rLength = der[offset++] & 0xff;
        byte[] r = Arrays.copyOfRange(der, offset, offset + rLength);
        offset += rLength;
        offset = skipTag(der, offset, 0x02);
        int sLength = der[offset++] & 0xff;
        byte[] s = Arrays.copyOfRange(der, offset, offset + sLength);
        byte[] out = new byte[64];
        copyUnsigned(r, out, 0);
        copyUnsigned(s, out, 32);
        return out;
    }

    static byte[] p1363ToDer(byte[] rs) {
        byte[] r = integer(Arrays.copyOfRange(rs, 0, 32));
        byte[] s = integer(Arrays.copyOfRange(rs, 32, 64));
        int length = 2 + r.length + 2 + s.length;
        byte[] der = new byte[2 + length];
        der[0] = 0x30;
        der[1] = (byte) length;
        der[2] = 0x02;
        der[3] = (byte) r.length;
        System.arraycopy(r, 0, der, 4, r.length);
        int sAt = 4 + r.length;
        der[sAt] = 0x02;
        der[sAt + 1] = (byte) s.length;
        System.arraycopy(s, 0, der, sAt + 2, s.length);
        return der;
    }

    private static int skipTag(byte[] der, int offset, int expected) {
        if (der[offset] != (byte) expected) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "ECDSA 签名不是 DER");
        }
        return offset + 1;
    }

    private static void copyUnsigned(byte[] value, byte[] dest, int destOffset) {
        byte[] trimmed = new BigInteger(1, value).toByteArray();
        int copyLength = Math.min(32, trimmed.length);
        System.arraycopy(trimmed, trimmed.length - copyLength, dest, destOffset + (32 - copyLength), copyLength);
    }

    private static byte[] integer(byte[] fixed) {
        return new BigInteger(1, fixed).toByteArray();
    }
}
