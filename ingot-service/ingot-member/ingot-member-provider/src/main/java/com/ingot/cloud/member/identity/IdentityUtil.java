package com.ingot.cloud.member.identity;

import java.util.ArrayList;
import java.util.List;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.collection.ListUtil;
import cn.hutool.core.util.BooleanUtil;
import com.ingot.cloud.member.api.model.convert.MemberUserConvert;
import com.ingot.cloud.member.api.model.domain.MemberRole;
import com.ingot.cloud.member.api.model.domain.MemberUser;
import com.ingot.cloud.member.service.biz.BizUserService;
import com.ingot.cloud.member.service.domain.MemberUserTenantService;
import com.ingot.framework.commons.constants.PermissionConstants;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.commons.model.security.UserDetailsRequest;
import com.ingot.framework.commons.model.security.UserDetailsResponse;
import com.ingot.framework.tenant.TenantEnv;

/**
 * <p>把会员账号映射为认证 {@link UserDetailsResponse}。</p>
 *
 * <p>只绑定请求明确选择且会员已加入的租户。未选租户时保留空上下文。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public class IdentityUtil {
    /**
     * 将会员账号转为登录所需的用户详情，并按账号状态填充权限。
     *
     * @param user          已查询到的会员账号
     * @param request       登录身份和所选租户
     * @param bizUserService 用于读取角色权限
     * @param tenants       会员与租户的绑定关系
     * @return 认证用户详情，账号不可用或需改密时提前返回
     * @throws BizException 所选租户不属于该会员
     */
    public static UserDetailsResponse map(MemberUser user,
                                          UserDetailsRequest request,
                                          BizUserService bizUserService,
                                          MemberUserTenantService tenants) {
        if (user == null) {
            throw new BizException(IamReasonCode.ACTION_DENIED);
        }

        // 账号维度：来自 member_user.enabled / member_user.locked
        boolean userEnabled = Boolean.TRUE.equals(user.getEnabled());
        boolean userLocked = Boolean.TRUE.equals(user.getLocked());

        UserDetailsResponse result = MemberUserConvert.INSTANCE.toUserDetails(user);
        result.setUserType(request.getUserType().getValue());
        result.setEnabled(userEnabled);
        result.setLocked(userLocked);

        // 账号不可用则无需查询 scope
        if (!userEnabled || userLocked) {
            return result;
        }

        Long tenant = request.getTenant();
        var allowed = tenants.loginTenants(user.getId(), tenant);
        if (tenant != null && allowed.stream().noneMatch(item -> tenant.toString().equals(item.getId()))) {
            throw new BizException(IamReasonCode.ACTION_DENIED);
        }
        result.setAllows(allowed);
        result.setTenant(tenant);
        List<String> scopes = new ArrayList<>();
        // 强制修改密码：仅下发初始密码修改权限
        if (BooleanUtil.isTrue(user.getMustChangePwd())) {
            scopes.add(PermissionConstants.INIT_PASSWORD);
            result.setScopes(scopes);
            return result;
        }

        if (tenant != null) {
            scopes.addAll(TenantEnv.applyAs(tenant, () -> getScopes(user, bizUserService)));
        }
        result.setScopes(scopes);
        return result;
    }

    private static List<String> getScopes(MemberUser user,
                                          BizUserService bizUserService) {
        List<MemberRole> roles = bizUserService.getUserRoles(user.getId());
        if (CollUtil.isEmpty(roles)) {
            return ListUtil.empty();
        }
        return roles.stream().map(MemberRole::getCode).toList();
    }

}
