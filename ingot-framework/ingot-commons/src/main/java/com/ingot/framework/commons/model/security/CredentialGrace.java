package com.ingot.framework.commons.model.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

/**
 * <p>仅在内部认证链路传输的口令周期和操作证明。时间采用规范 UTC 文本保留微秒。</p>
 * @author jy
 * @since 1.0.0
 */
public final class CredentialGrace {
    private CredentialGrace() {}
    /** IAM 登录判定，禁止由请求参数填充。 */
    public static final String META = "iam.passwordWindow";
    private static final String HASH = "[a-f0-9]{64}";

    /** 固定绑定一次服务端操作和一个口令周期。 */
    public record Request(@NotBlank @Pattern(regexp=HASH) String operation,
            @Positive long accountId, @NotNull UserTypeEnum userType,
            @NotBlank String changedAt, @PositiveOrZero long epoch,
            @NotBlank @Pattern(regexp=HASH) String policy, @NotBlank String deadline,
            @NotBlank @Pattern(regexp=HASH) String digest) {
        /** 创建后不得延长截止或替换代次。 */
        public static Request create(String operation, long account, String changedAt, long epoch,
                                     String policy, Instant deadline) {
            String digest = hash(operation + "|" + account + "|ADMIN|" + changedAt + "|" + epoch + "|" + policy + "|" + deadline);
            return new Request(operation, account, UserTypeEnum.ADMIN, changedAt, epoch, policy, deadline.toString(), digest);
        }
        /** 仅接受唯一的规范化请求。 */
        public boolean matches() {
            try {
                return equals(create(operation, accountId, Instant.parse(changedAt).toString(), epoch, policy, Instant.parse(deadline)));
            } catch (java.time.DateTimeException invalid) { return false; }
        }
        @Override public String toString() { return "GraceRequest[redacted]"; }
    }
    /** 只有 Auth 持久化的不可逆终态可用于确认。 */
    public record Resolution(@Valid @NotNull Request request,
            @NotNull @Pattern(regexp="ACTIVATED|ABORTED") String outcome) {}
    /** 应答不返回账号、口令或剩余额度。 */
    public record Reply(String digest, String status) {}

    /** 固定元数据的 SHA-256 摘要，身份认证另由端点签名负责。 */
    public static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
