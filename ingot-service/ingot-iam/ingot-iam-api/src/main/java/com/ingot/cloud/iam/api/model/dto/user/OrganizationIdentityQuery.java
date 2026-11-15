package com.ingot.cloud.iam.api.model.dto.user;

/**
 * <p>为经 token 认证的账号实时解析单一租户成员，不携带密码。</p>
 * @author jy
 * @since 1.0.0
 * @param accountId Auth 验证的账号
 * @param tenantId 目标租户
 */
public record OrganizationIdentityQuery(String accountId, String tenantId) { }
