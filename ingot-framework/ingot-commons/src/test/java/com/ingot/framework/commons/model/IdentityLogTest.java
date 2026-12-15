package com.ingot.framework.commons.model;

import com.ingot.framework.commons.model.common.AuthFailureDTO;
import com.ingot.framework.commons.model.common.AuthSuccessDTO;
import com.ingot.framework.commons.model.security.UserDetailsRequest;
import com.ingot.framework.commons.model.security.UserDetailsResponse;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * <p>认证消息允许内部传递原值，调试输出不得包含登录名或凭证。</p>
 * @author jy
 * @since 1.0.0
 */
class IdentityLogTest {
    @Test
    void debugOutputOmitsIdentityAndCredentials() {
        String marker = "sensitive-marker";
        var request = new UserDetailsRequest();
        request.setUsername(marker);
        request.setSocialCode(marker);
        var response = new UserDetailsResponse();
        response.setUsername(marker);
        response.setPassword(marker);
        var failure = new AuthFailureDTO();
        failure.setUsername(marker);
        failure.setErrorMessage(marker);
        var success = new AuthSuccessDTO();
        success.setUsername(marker);
        for (var message : new Object[]{request, response, failure, success}) {
            assertFalse(message.toString().contains(marker));
        }
    }
}
