package com.ingot.cloud.auth.service.biz.impl;

import com.ingot.cloud.iam.api.rpc.RemoteIamUserDetailsService;
import com.ingot.framework.commons.model.security.UserDetailsRequest;
import com.ingot.framework.commons.model.security.UserDetailsResponse;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.security.core.userdetails.RemoteUserDetailsService;
import lombok.RequiredArgsConstructor;
import com.ingot.framework.commons.constants.SecurityMutationConstants;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;

/**
 * <p>Description  : DefaultRemoteUserDetailsService.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2022/11/30.</p>
 * <p>Time         : 4:05 PM.</p>
 */
@RequiredArgsConstructor
public class DefaultIamRemoteUserDetailsService implements RemoteUserDetailsService {
    private final RemoteIamUserDetailsService iamApi;

    @Override
    public boolean supports(UserDetailsRequest params) {
        return params.getUserType() == UserTypeEnum.ADMIN;
    }

    @Override
    public R<UserDetailsResponse> fetchUserDetails(UserDetailsRequest params) {
        try {
            var response = iamApi.getUserAuthDetails(params);
            if (response != null) return response;
        } catch (com.ingot.framework.feign.exception.InFeignException failure) {
            if (!SecurityMutationConstants.UNAVAILABLE_CODE.equals(failure.getCode())) throw failure;
        } catch (feign.FeignException failure) {
            if (failure.status() >= 400 && failure.status() < 500) throw failure;
        }
        throw new OAuth2AuthenticationException(new OAuth2Error(SecurityMutationConstants.UNAVAILABLE_CODE,
                SecurityMutationConstants.UNAVAILABLE_MESSAGE, null));
    }
}
