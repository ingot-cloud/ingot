package com.ingot.cloud.auth.api.model.dto;

import com.ingot.framework.commons.model.bff.OrganizationQuery;

/**
 * <p>携带当前 token 证明的组织分页内部请求。</p>
 * @author jy
 * @since 1.0.0
 * @param proof 当前正式会话证明
 * @param query 分页与搜索
 */
public record TenantOrganizationRequest(TenantSessionProof proof, OrganizationQuery query) { }
