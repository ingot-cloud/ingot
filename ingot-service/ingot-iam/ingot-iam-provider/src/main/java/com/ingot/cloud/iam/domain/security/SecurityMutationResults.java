package com.ingot.cloud.iam.domain.security;

import com.ingot.framework.commons.model.security.*;

/**
 * <p>只读本地安全变更结果端口；不能由查询请求驱动业务提交或解除Auth阻断。</p>
 * @author jy
 * @since 1.0.0
 */
public interface SecurityMutationResults {
    /** 返回与固定元数据完全一致的持久结果；未知必须失败。 */
    SecurityMutationResult result(SecurityMutationRequest request);
}
