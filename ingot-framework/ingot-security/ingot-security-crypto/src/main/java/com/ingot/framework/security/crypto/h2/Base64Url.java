package com.ingot.framework.security.crypto.h2;

import java.util.Base64;

/**
 * 严格 Base64url：无填充，拒绝标准 Base64 字符、空白和非规范编码。
 */
public final class Base64Url {

    private Base64Url() {
    }

    public static byte[] decode(String value) {
        if (value == null || value.isEmpty()) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "base64url 为空");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '_';
            if (!ok) {
                throw new H2Exception(H2Exception.Kind.MALFORMED, "base64url 含非法字符");
            }
        }
        final byte[] raw;
        try {
            raw = Base64.getUrlDecoder().decode(value);
        } catch (IllegalArgumentException ex) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "base64url 无法解码", ex);
        }
        if (!encode(raw).equals(value)) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "base64url 不是规范编码");
        }
        return raw;
    }

    public static String encode(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }
}
