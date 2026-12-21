package com.ingot.cloud.file;

/**
 * <p>受控响应不包含内部异常或存储定位。</p>
 * @author jy
 * @since 1.0.0
 */
final class FileFailure extends RuntimeException {
    final int status;
    final String code;
    final Integer suggested;
    FileFailure(int status, String code) { this(status,code,null); }
    FileFailure(int status, String code, Integer suggested) {
        super(code);
        this.status=status;
        this.code=code;
        this.suggested=suggested;
    }
    static void input(boolean valid) { if (!valid) throw new FileFailure(400,"InvalidArgument"); }
    static void access(boolean valid) { if (!valid) throw new FileFailure(403,"ActionDenied"); }
    static void found(boolean ok) { if (!ok) throw new FileFailure(404,"ObjectNotFound"); }
    static void state(boolean valid) { if (!valid) throw new FileFailure(409,"FileStateConflict"); }
    static FileFailure unavailable() { return new FileFailure(503,"AuthorizationUnavailable"); }
}
