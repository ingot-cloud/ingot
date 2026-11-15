package com.ingot.cloud.iam.api.model.dto.user;

import java.util.List;
import com.ingot.framework.commons.model.iam.AuthorizationContext;

/**
 * <p>实时验证后的目标成员资料，不包含凭证或旧组织权限。</p>
 * @author jy
 * @since 1.0.0
 * @param context 目标成员身份
 * @param username 当前账号名称
 * @param deptIds 目标组织部门
 */
public record OrganizationIdentity(AuthorizationContext context, String username, List<Long> deptIds) { }
