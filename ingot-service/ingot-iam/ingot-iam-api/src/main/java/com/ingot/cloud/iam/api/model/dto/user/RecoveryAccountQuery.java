package com.ingot.cloud.iam.api.model.dto.user;

/**
 * <p>仅由Auth已验证的原操作确定账号与初始凭证门禁，不查询组织成员或业务权限。</p>
 * @param accountId 账本结果中的可信账号
 * @param initialCredentialLogin 原新鲜凭证登录；仍须由Auth校验未变化的凭据代次
 * @author jy
 * @since 1.0.0
 */
public record RecoveryAccountQuery(String accountId, boolean initialCredentialLogin) { }
