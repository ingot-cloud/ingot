package com.ingot.cloud.iam.api.model.dto.user;

import com.ingot.framework.commons.model.iam.AuthorizationDomain;

/**
 * <p>Auth在会话激活前解析当前成员，账号与域必须来自已验证的候选而非浏览器。</p>
 * @param accountId 可信全局账号
 * @param domain 当前管理域
 * @param tenantId 租户域组织；平台为空
 * @param initialCredentialLogin 初次凭证登录允许进入强制改密门禁；切换不得为true
 * @author jy
 * @since 1.0.0
 */
public record SessionIdentityQuery(String accountId, AuthorizationDomain domain, String tenantId,
        boolean initialCredentialLogin) { }
