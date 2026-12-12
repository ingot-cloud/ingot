package com.ingot.framework.security.crypto.h2;

/**
 * h2 协议处理失败。调用方按 {@link Kind} 映射成认证通过前的明文错误。
 */
public final class H2Exception extends RuntimeException {

    public enum Kind {
        MALFORMED,
        INTEGRITY,
        UNWRAP
    }

    private final Kind kind;

    public H2Exception(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public H2Exception(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
