package com.ingot.framework.commons.model.security;

import java.time.Instant;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

/**
 * <p>账本任务完成后发送固定声明。只允许原 IAM 终态与同代执行者确认。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public record SecurityMutationConfirmation(@NotNull @Valid SecurityMutationRequest request,
        @Positive long fence, @NotNull SecurityMutationStatus status,
        @NotBlank @Size(max = 128) String incarnation, @NotNull Instant completedAt, @Min(90) int days) {

    /** 用完整元数据和执行代次匹配持久结果。 */
    public boolean matches(SecurityMutationResult result) {
        return result != null && result.terminal() && request.equals(result.request())
                && status == result.status() && fence == result.fence();
    }

    /** 收到确认才能记录 ACKED，拒绝短于固定承诺或其他实例的回执。 */
    public void verify(Receipt receipt) {
        if (receipt == null || !equals(receipt.confirmation()) || receipt.retainUntil() == null
                || receipt.retainUntil().getNano() % 1000 != 0
                || receipt.retainUntil().isBefore(floor(days))) {
            throw new IllegalArgumentException("Invalid mutation confirmation receipt");
        }
    }

    /** 保护起点不得早于执行硬截止和任务完成时间。 */
    public Instant floor(int localDays) {
        return (completedAt.isAfter(request.deadline()) ? completedAt : request.deadline())
                .plus(java.time.Duration.ofDays(Math.max(days, localDays)));
    }

    /** IAM 仅回传已持久化的绝对回收时刻，重复请求不重新计时。 */
    public record Receipt(SecurityMutationConfirmation confirmation, Instant retainUntil) {
        @Override public String toString() { return "Receipt[redacted]"; }
    }

    @Override public String toString() { return "SecurityMutationConfirmation[redacted]"; }
}
