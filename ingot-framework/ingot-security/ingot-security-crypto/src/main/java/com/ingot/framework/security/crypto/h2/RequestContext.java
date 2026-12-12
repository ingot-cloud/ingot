package com.ingot.framework.security.crypto.h2;

/**
 * 请求上下文和响应附加认证数据。布局见协议第 5 节和第 9 节。
 */
public final class RequestContext {

    public static final byte LAYOUT = 0x02;
    public static final String VERSION = "h2";
    public static final String CONTENT_TYPE = "application/vnd.ingot.crypto";

    private RequestContext() {
    }

    public static byte[] build(SuiteId suite,
                                String kid,
                                byte[] wrappedKey,
                                byte[] nonce,
                                String timestamp,
                                String method,
                                String gatewayPath,
                                String rawQuery,
                                String bffContextVersion) {
        if (nonce == null || nonce.length != 16) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "nonce 必须是 16 字节");
        }
        byte[] headers = Canonical.concat(
                Canonical.lp(Canonical.ascii("content-type")),
                Canonical.lp(Canonical.ascii(CONTENT_TYPE)),
                Canonical.lp(Canonical.ascii("in-bff-context-version")),
                Canonical.lp(Canonical.ascii(bffContextVersion == null ? "" : bffContextVersion)));
        return Canonical.concat(
                new byte[]{LAYOUT},
                Canonical.lp(Canonical.ascii(VERSION)),
                Canonical.lp(Canonical.ascii(suite.wireName())),
                Canonical.lp(Canonical.ascii(kid)),
                Canonical.lp(wrappedKey),
                Canonical.lp(nonce),
                Canonical.lp(Canonical.ascii(timestamp)),
                Canonical.lp(Canonical.ascii(method)),
                Canonical.lp(Canonical.ascii(gatewayPath)),
                Canonical.lp(Canonical.ascii(rawQuery == null ? "" : rawQuery)),
                Canonical.lp(headers));
    }

    public static byte[] responseAad(SuiteId suite, byte[] requestContext, int status, String kid, String hint) {
        if (status < 100 || status > 599) {
            throw new H2Exception(H2Exception.Kind.MALFORMED, "状态码超出范围");
        }
        String statusText = Integer.toString(status);
        return Canonical.concat(
                new byte[]{LAYOUT},
                Canonical.lp(Hashing.digest(suite, requestContext)),
                Canonical.lp(Canonical.ascii(statusText)),
                Canonical.lp(Canonical.ascii(kid)),
                Canonical.lp(Canonical.ascii(hint == null ? "" : hint)));
    }
}
