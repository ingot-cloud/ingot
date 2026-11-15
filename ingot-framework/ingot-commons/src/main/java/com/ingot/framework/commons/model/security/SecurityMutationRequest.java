package com.ingot.framework.commons.model.security;

import java.time.Instant;
import jakarta.validation.constraints.*;

/**
 * <p>固定安全变更的非敏感元数据；不接受密码、token或Cookie载荷。</p>
 * @param id 服务端操作标识
 * @param accountId 全局账号
 * @param userType 账号域
 * @param tenantId 既有正式会话撤销的租户范围
 * @param expectedVersion 业务乐观版本
 * @param type 已授权的变更类型
 * @param requestDigest 固定元数据摘要
 * @param deadline IAM执行硬截止，不能自动解除Auth阻断
 * @author jy
 * @since 1.0.0
 */
public record SecurityMutationRequest(@NotBlank @Pattern(regexp="[A-Za-z0-9_-]{16,64}") String id,
        @NotNull @Positive Long accountId, @NotNull UserTypeEnum userType, @NotNull Long tenantId,
        @NotNull Long expectedVersion, @NotNull SecurityMutationType type,
        @NotBlank @Pattern(regexp="[a-f0-9]{64}") String requestDigest, @NotNull Instant deadline) {
    /** 内部元数据不写入日志。 */
    @Override public String toString() { return "SecurityMutationRequest[redacted]"; }
}
