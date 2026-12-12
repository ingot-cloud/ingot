package com.ingot.framework.security.crypto.h2;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 协议使用的长度前缀和字节拼接。长度用两个字节的大端整数。
 */
public final class Canonical {

    public static final int MAX_FIELD = 65535;

    private Canonical() {
    }

    public static byte[] ascii(String value) {
        if (value == null) {
            return new byte[0];
        }
        byte[] raw = value.getBytes(StandardCharsets.US_ASCII);
        if (raw.length != value.length()) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "字段不是 ASCII");
        }
        return raw;
    }

    public static byte[] lp(byte[] value) {
        byte[] body = value == null ? new byte[0] : value;
        if (body.length > MAX_FIELD) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "字段超过 65535 字节");
        }
        byte[] out = new byte[2 + body.length];
        out[0] = (byte) ((body.length >>> 8) & 0xff);
        out[1] = (byte) (body.length & 0xff);
        System.arraycopy(body, 0, out, 2, body.length);
        return out;
    }

    public static byte[] concat(byte[]... parts) {
        int size = 0;
        for (byte[] part : parts) {
            size += part.length;
        }
        byte[] out = new byte[size];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, offset, part.length);
            offset += part.length;
        }
        return out;
    }

    public static boolean equal(byte[] left, byte[] right) {
        return Arrays.equals(left, right);
    }
}
