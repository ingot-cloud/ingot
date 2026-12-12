package com.ingot.framework.security.oauth2.server.authorization.authentication;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.commons.constants.InOAuth2ParameterNames;
import com.ingot.framework.commons.model.enums.CommonStatusEnum;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.security.TokenAuthTypeEnum;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.commons.model.status.BaseErrorCode;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.core.InAuthorizationGrantType;
import com.ingot.framework.security.oauth2.server.authorization.settings.ExtConfigurationSettingNames;
import com.ingot.framework.security.oauth2.server.authorization.web.authentication.DefaultAuthenticationFailureHandler;
import com.ingot.framework.security.oauth2.server.authorization.web.authentication.OAuth2PreAuthorizationCodeRequestUserDetailsAuthenticationConverter;
import com.ingot.framework.security.oauth2.server.authorization.web.authentication.OAuth2UserDetailsPasswordAuthenticationConverter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>预授权凭证校验按预授权 grant 准入，仍校验密码且不能升级为直接 password grant。</p>
 * @author jy
 * @since 1.0.0
 */
class PreAuthorizationCredentialAdmissionTest {
    @AfterEach
    void clearContext() { SecurityContextHolder.clearContext(); }

    @Test
    void preAuthorizationOnlyClientCanVerifyPasswordWithoutPasswordGrant() throws Exception {
        var client = client(InAuthorizationGrantType.PRE_AUTHORIZATION_CODE);
        SecurityContextHolder.getContext().setAuthentication(new OAuth2ClientAuthenticationToken(client, ClientAuthenticationMethod.NONE, null));
        var token = new OAuth2PreAuthorizationCodeRequestUserDetailsAuthenticationConverter().convert(request("correct-password"));
        assertTrue(token instanceof OAuth2PreAuthorizationUserDetailsAuthenticationToken);
        assertSame(InAuthorizationGrantType.PASSWORD, ((OAuth2UserDetailsAuthenticationToken) token).getGrantType());
        assertTrue(provider().authenticate(token).isAuthenticated());
    }

    @Test
    void addingPreGrantParametersCannotOpenDirectPasswordGrant() throws Exception {
        var client = client(InAuthorizationGrantType.PRE_AUTHORIZATION_CODE);
        SecurityContextHolder.getContext().setAuthentication(new OAuth2ClientAuthenticationToken(client, ClientAuthenticationMethod.NONE, null));
        var request = request("correct-password");
        request.setParameter("grant_type", InAuthorizationGrantType.PASSWORD.getValue());
        var token = new OAuth2UserDetailsPasswordAuthenticationConverter().convert(request);
        assertFalse(token instanceof OAuth2PreAuthorizationUserDetailsAuthenticationToken);
        var failure = assertThrows(OAuth2AuthenticationException.class, () -> provider().authenticate(token));
        assertEquals(OAuth2ErrorCodes.UNAUTHORIZED_CLIENT, failure.getError().getErrorCode());
    }

    @ParameterizedTest
    @EnumSource(AuthorizationDomain.class)
    void unknownAccountAndIncorrectPasswordShareOnePublicMessage(AuthorizationDomain domain) throws Exception {
        var provider = provider();
        assertInvalidLogin(provider, domain);
        provider.setUserDetailsServiceManager(token -> {
            throw new UsernameNotFoundException("internal details");
        });
        assertInvalidLogin(provider, domain);
    }

    private void assertInvalidLogin(OAuth2UserDetailsAuthenticationProvider provider,
                                    AuthorizationDomain domain) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(new OAuth2ClientAuthenticationToken(
                client(InAuthorizationGrantType.PRE_AUTHORIZATION_CODE), ClientAuthenticationMethod.NONE, null));
        var request = request("wrong-password");
        request.setParameter(InOAuth2ParameterNames.DOMAIN, domain.getValue());
        var token = new OAuth2PreAuthorizationCodeRequestUserDetailsAuthenticationConverter().convert(request);
        var failure = assertThrows(BadCredentialsException.class, () -> provider.authenticate(token));
        var response = new MockHttpServletResponse();
        new DefaultAuthenticationFailureHandler().onAuthenticationFailure(request, response, failure);
        var body = new ObjectMapper().readTree(response.getContentAsString(StandardCharsets.UTF_8));
        assertEquals(400, response.getStatus());
        assertEquals(BaseErrorCode.BAD_REQUEST.getCode(), body.path("code").asText());
        assertEquals("账号或密码不正确，请重新输入", body.path("message").asText());
    }

    @Test
    void passwordOnlyClientCannotBorrowPreAuthorizationButKeepsItsOwnGrant() throws Exception {
        var client = new OAuth2ClientAuthenticationToken(client(InAuthorizationGrantType.PASSWORD), ClientAuthenticationMethod.NONE, null);
        SecurityContextHolder.getContext().setAuthentication(client);
        var preAuthorization = new OAuth2PreAuthorizationCodeRequestUserDetailsAuthenticationConverter().convert(request("correct-password"));
        assertEquals(OAuth2ErrorCodes.UNAUTHORIZED_CLIENT, assertThrows(OAuth2AuthenticationException.class,
                () -> provider().authenticate(preAuthorization)).getError().getErrorCode());
        var direct = OAuth2UserDetailsAuthenticationToken.unauthenticated("account", "correct-password", InAuthorizationGrantType.PASSWORD, client);
        assertTrue(provider().authenticate(direct).isAuthenticated());
    }

    @Test
    void missingClientIsInvalidClientForBothCredentialEntryTypes() throws Exception {
        var direct = OAuth2UserDetailsAuthenticationToken.unauthenticated("account", "correct-password", InAuthorizationGrantType.PASSWORD, null);
        for (var request : List.of(direct, new OAuth2PreAuthorizationUserDetailsAuthenticationToken(direct))) {
            assertEquals(OAuth2ErrorCodes.INVALID_CLIENT, assertThrows(OAuth2AuthenticationException.class,
                    () -> provider().authenticate(request)).getError().getErrorCode());
        }
    }

    private RegisteredClient client(AuthorizationGrantType grant) {
        return RegisteredClient.withId("fixture-client").clientId("fixture-client")
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE).authorizationGrantType(grant)
                .redirectUri("https://tenant.test/callback")
                .clientSettings(ClientSettings.builder().setting(ExtConfigurationSettingNames.CLIENT_STATUS, CommonStatusEnum.ENABLE.getValue()).build())
                .tokenSettings(TokenSettings.builder().setting(ExtConfigurationSettingNames.TOKEN_AUTH_TYPE, TokenAuthTypeEnum.STANDARD.getValue()).build()).build();
    }

    private OAuth2UserDetailsAuthenticationProvider provider() throws Exception {
        var provider = new OAuth2UserDetailsAuthenticationProvider();
        provider.setUserDetailsServiceManager(token -> InUser.userDetails(1L, UserTypeEnum.ADMIN.getValue(), null,
                "account", "{noop}correct-password", true, true, true, true, List.of(), Map.of(), List.of(), Map.of()));
        provider.afterPropertiesSet();
        return provider;
    }

    private MockHttpServletRequest request(String password) {
        var request = new MockHttpServletRequest("POST", "/oauth2/pre_authorize");
        request.setParameter(InOAuth2ParameterNames.PRE_GRANT_TYPE, "password");
        request.setParameter("username", "account");
        request.setParameter("password", password);
        request.setParameter(InOAuth2ParameterNames.USER_TYPE, UserTypeEnum.ADMIN.getValue());
        request.setParameter(InOAuth2ParameterNames.DOMAIN, "TENANT");
        return request;
    }
}
