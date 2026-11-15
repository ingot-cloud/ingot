package com.ingot.framework.commons.model.security;

/**
 * <p>IAM只读终态证明；缺失、超时和非终态均不能解除Auth阻断。</p>
 * @param request 固定操作元数据
 * @param status 持久本地事务状态
 * @param fence 当前执行代次
 * @author jy
 * @since 1.0.0
 */
public record SecurityMutationResult(SecurityMutationRequest request, SecurityMutationStatus status, long fence) {
    /** 只有本地事务已经结束才有确定结论。 */
    public boolean terminal() { return status == SecurityMutationStatus.COMMITTED || status == SecurityMutationStatus.ROLLED_BACK; }
    /** 不记录内部元数据。 */
    @Override public String toString() { return "SecurityMutationResult[redacted]"; }
}
