package com.ingot.cloud.member.service.biz.impl;

import java.util.List;

import com.ingot.cloud.member.api.model.convert.MemberUserConvert;
import com.ingot.cloud.member.api.model.domain.MemberUser;
import com.ingot.cloud.member.api.model.dto.user.MemberUserInfoDTO;
import com.ingot.cloud.member.service.biz.BizAuthService;
import com.ingot.cloud.member.service.domain.MemberUserService;
import com.ingot.cloud.member.service.domain.MemberUserTenantService;
import com.ingot.framework.commons.model.common.TenantMainDTO;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.core.OAuth2ErrorUtils;
import com.ingot.framework.tenant.TenantEnv;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * <p>Description  : BizAuthServiceImpl.</p>
 * <p>Author       : jy.</p>
 * <p>Date         : 2025/12/3.</p>
 * <p>Time         : 17:30.</p>
 */
@Service
@RequiredArgsConstructor
public class BizAuthServiceImpl implements BizAuthService {
    private final MemberUserTenantService userTenantService;
    private final MemberUserService userService;

    @Override
    public MemberUserInfoDTO getUserInfo(InUser user) {
        // 使用当前用户 tenant 进行操作
        return TenantEnv.applyAs(user.getTenantId(), () -> {
            Long userId = user.getId();

            MemberUser userInfo = userService.getById(userId);
            if (userInfo == null) {
                OAuth2ErrorUtils.throwInvalidRequest("用户异常");
            }

            List<TenantMainDTO> allows = userTenantService.loginTenants(userId, null);
            allows.forEach(item -> item.setMain(item.getId().equals(String.valueOf(user.getTenantId()))));

            MemberUserInfoDTO result = new MemberUserInfoDTO();
            result.setUser(MemberUserConvert.INSTANCE.toUserBaseInfo(userInfo));
            result.setRoles(user.getRoleCodeList());
            result.setAllows(allows);
            return result;
        });
    }
}
