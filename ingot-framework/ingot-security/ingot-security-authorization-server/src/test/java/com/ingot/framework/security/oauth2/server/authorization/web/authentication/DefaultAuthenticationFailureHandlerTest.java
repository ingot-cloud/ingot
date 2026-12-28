package com.ingot.framework.security.oauth2.server.authorization.web.authentication;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.commons.model.security.CredentialExpirationReason;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.commons.model.status.BaseErrorCode;
import com.ingot.framework.security.core.InSecurityMessageSource;
import com.ingot.framework.security.core.userdetails.CredentialExpirationMessageResolver;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.core.userdetails.InUserDetailsChecker;
import com.ingot.framework.security.core.userdetails.InUserMetaKeys;
import com.ingot.framework.security.core.userdetails.LoginFailureMessageProperties;
import com.ingot.framework.security.core.userdetails.UserFacingCredentialsExpiredException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AccountExpiredException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.CredentialsExpiredException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证公开过期提示保留动态配置，同时普通和内部认证异常仍不泄露原始消息。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class DefaultAuthenticationFailureHandlerTest {
    private static final String CREDENTIALS_FALLBACK = "登录凭证已过期，请更新凭证后重试";
    private static final String INTERNAL_DETAILS = "server-internal-details";

    @ParameterizedTest
    @EnumSource(CredentialExpirationReason.class)
    void sceneMessagesRemainCurrentAndLiteralInActualHttpResponse(CredentialExpirationReason reason) throws Exception {
        var values = new HashMap<String, Object>();
        var environment = new MockEnvironment().withProperty("support", "不能替换为这个值");
        environment.getPropertySources().addFirst(new MapPropertySource("live-login-messages", values));
        var checker = new InUserDetailsChecker(new InSecurityMessageSource(),
                new CredentialExpirationMessageResolver(environment));
        var user = InUser.userDetails(1L, UserTypeEnum.ADMIN.getValue(), 10L, "user", "hash",
                true, true, false, true, List.of(),
                Map.of(InUserMetaKeys.CREDENTIAL_EXPIRATION_REASON, reason.getValue()), List.of(), Map.of());
        String key = LoginFailureMessageProperties.PREFIX + switch (reason) {
            case INITIAL_PASSWORD_EXPIRED -> ".initial-password-expired";
            case PASSWORD_EXPIRED -> ".password-expired";
            case UNKNOWN -> ".credentials-expired";
        };
        String fallback = switch (reason) {
            case INITIAL_PASSWORD_EXPIRED -> "初始密码或重置后的密码已过期，请联系管理员重置密码后再登录。";
            case PASSWORD_EXPIRED -> "密码已过期，当前无法登录，请联系管理员重置密码后再登录。";
            case UNKNOWN -> "登录密码已过期，请联系管理员重置密码后再登录。";
        };
        values.put(key, "请联系 {0}，${support} 保持原文");
        assertEquals("请联系 {0}，${support} 保持原文", message(assertThrows(
                UserFacingCredentialsExpiredException.class, () -> checker.check(user))));
        values.put(key, "请联系服务台重新设置密码");
        assertEquals("请联系服务台重新设置密码", message(assertThrows(
                CredentialsExpiredException.class, () -> checker.check(user))));
        values.put(key, " ");
        assertEquals(fallback, message(assertThrows(CredentialsExpiredException.class, () -> checker.check(user))));
        values.remove(key);
        assertEquals(fallback, message(assertThrows(CredentialsExpiredException.class, () -> checker.check(user))));
    }

    @Test
    void unmarkedCredentialAndInternalFailuresKeepSafeMessages() throws Exception {
        assertEquals(CREDENTIALS_FALLBACK, message(new CredentialsExpiredException(INTERNAL_DETAILS)));
        assertEquals(BaseErrorCode.INTERNAL_SERVER_ERROR.getText(),
                message(new AuthenticationServiceException(INTERNAL_DETAILS)));
        assertEquals(BaseErrorCode.INTERNAL_SERVER_ERROR.getText(), message(new OAuth2AuthenticationException(
                new OAuth2Error(OAuth2ErrorCodes.SERVER_ERROR, INTERNAL_DETAILS, null))));
        assertEquals("认证未通过，请检查登录信息后重试", message(new BadCredentialsException(INTERNAL_DETAILS)));
    }

    @Test
    void accountStatusFailuresKeepTheirSpecificMessages() throws Exception {
        assertEquals("账号已锁定，请稍后重试或联系管理员", message(new LockedException(INTERNAL_DETAILS)));
        assertEquals("账号已停用，请联系管理员", message(new DisabledException(INTERNAL_DETAILS)));
        assertEquals("账号已过期，请联系管理员", message(new AccountExpiredException(INTERNAL_DETAILS)));
    }

    @Test
    void emptyUserFacingMessageUsesSafeFallback() throws Exception {
        for (String blank : new String[]{null, "", " \t"}) {
            assertEquals(CREDENTIALS_FALLBACK, message(new UserFacingCredentialsExpiredException(blank)));
        }
    }

    @Test
    void unavailableAccountDoesNotPublishBadPasswordOrLeakDetails() throws Exception {
        var request = new MockHttpServletRequest();
        request.setParameter("username", "fixture");
        var response = new MockHttpServletResponse();
        var error = new org.springframework.security.oauth2.core.OAuth2Error(
                com.ingot.framework.commons.constants.SecurityMutationConstants.UNAVAILABLE_CODE, INTERNAL_DETAILS, null);
        try (var events = org.mockito.Mockito.mockStatic(com.ingot.framework.core.context.SpringContextHolder.class)) {
            new DefaultAuthenticationFailureHandler().onAuthenticationFailure(request, response,
                    new OAuth2AuthenticationException(error));
            events.verifyNoInteractions();
        }
        assertEquals(503, response.getStatus());
        assertFalse(response.getContentAsString(StandardCharsets.UTF_8).contains(INTERNAL_DETAILS));
    }

    private String message(AuthenticationException exception) throws Exception {
        var response = new MockHttpServletResponse();
        new DefaultAuthenticationFailureHandler().onAuthenticationFailure(new MockHttpServletRequest(), response, exception);
        var body = new ObjectMapper().readTree(response.getContentAsString(StandardCharsets.UTF_8));
        assertEquals(400, response.getStatus());
        assertEquals(exception instanceof OAuth2AuthenticationException ? OAuth2ErrorCodes.SERVER_ERROR
                : BaseErrorCode.BAD_REQUEST.getCode(), body.get("code").asText());
        assertFalse(body.get("message").asText().contains(INTERNAL_DETAILS));
        return body.get("message").asText();
    }
}
