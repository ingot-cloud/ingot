package com.ingot.cloud.iam.api.model.dto.user;

import com.ingot.framework.commons.model.bff.OrganizationQuery;

/**
 * <p>Auth 严格验证当前 token 后传入的账号组织查询，不对浏览器开放。</p>
 * @author jy
 * @since 1.0.0
 * @param accountId token 证明的账号
 * @param currentTenantId 当前会话组织
 * @param query 分页及搜索条件
 */
public record OrganizationAccountQuery(String accountId, String currentTenantId, OrganizationQuery query) { }
