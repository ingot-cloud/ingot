package com.ingot.cloud.member.identity;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.ingot.cloud.member.api.model.domain.MemberUser;
import com.ingot.cloud.member.service.biz.BizUserService;
import com.ingot.cloud.member.service.domain.MemberUserTenantService;
import com.ingot.cloud.member.service.domain.MemberUserService;
import com.ingot.framework.data.mybatis.crypto.FieldBindings;
import com.ingot.framework.security.account.web.support.AuthContextSupport;
import com.ingot.framework.commons.model.security.UserDetailsRequest;
import com.ingot.framework.commons.model.security.UserDetailsResponse;
import com.ingot.framework.commons.model.security.UserIdentityTypeEnum;
import com.ingot.framework.security.core.identity.UserIdentityResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * <p>Description  : UsernameIdentityResolver.</p>
 * <p>Author       : jy.</p>
 * <p>Date         : 2025/12/3.</p>
 * <p>Time         : 15:24.</p>
 */
@Service
@RequiredArgsConstructor
public class UsernameIdentityResolver implements UserIdentityResolver {
    private final FieldBindings fields;
    private final MemberUserService memberUserService;

    private final BizUserService bizUserService;
    private final MemberUserTenantService tenants;
    private final AuthContextSupport authContextSupport;

    @Override
    public boolean supports(UserIdentityTypeEnum type) {
        return type == UserIdentityTypeEnum.USERNAME;
    }

    @Override
    public UserDetailsResponse load(UserDetailsRequest request) {
        String username = request.getUsername();
        // 1.作为手机号查询
        MemberUser user = memberUserService.getOne(Wrappers.<MemberUser>lambdaQuery()
                .func(w -> fields.eq(w, MemberUser::getPhone, null, username)));
        if (user == null) {
            // 2.作为用户名查询
            user = memberUserService.getOne(Wrappers.<MemberUser>lambdaQuery()
                    .func(w -> fields.eq(w, MemberUser::getUsername, null, username)));
            FieldBindings.checked(user, MemberUser::getUsername, username);
        } else {
            FieldBindings.checked(user, MemberUser::getPhone, username);
        }
        UserDetailsResponse response = IdentityUtil.map(user, request, bizUserService, tenants);
        // 用户名/密码登录：由账号域共享工具填充认证上下文
        // Member 当前 baseline 未启用锁定 / 密码过期策略，AuthContextSupport 会自动降级
        authContextSupport.fill(response, user.getId(), request.getUserType());
        return response;
    }
}
