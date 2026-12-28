package com.ingot.cloud.iam.domain.security;

import com.ingot.framework.commons.model.security.SecurityMutationConfirmation;

/**
 * <p>仅确认已落地的双方终态，不持有变更执行权限。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public interface MutationConfirmations {
    /** 未知或不匹配时拒绝，不得创建意图。 */
    SecurityMutationConfirmation.Receipt confirm(SecurityMutationConfirmation proof);
}
