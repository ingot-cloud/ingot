package com.ingot.cloud.auth.config;

import com.ingot.cloud.auth.ledger.JdbcSecurityLedger;
import com.ingot.cloud.auth.ledger.LedgerAuthorizations;
import com.ingot.cloud.auth.ledger.LedgerPreAuthorizationSessions;
import com.ingot.framework.commons.utils.CookieUtil;
import com.ingot.framework.security.config.annotation.web.configurers.InHttpConfigurersAdapter;
import com.ingot.framework.security.core.userdetails.OAuth2UserDetailsServiceManager;
import com.ingot.framework.security.oauth2.core.InOAuth2AuthProperties;
import com.ingot.framework.security.oauth2.core.InOAuth2ResourceProperties;
import com.ingot.framework.security.oauth2.core.PermitResolver;
import com.ingot.framework.security.oauth2.server.authorization.OnlineTokenService;
import com.ingot.framework.security.oauth2.server.authorization.SessionStoreAvailability;
import com.ingot.framework.tenant.TenantHttpConfigurer;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * <p>用 Auth 的两条安全链验证登录页下线后不会恢复默认表单或跳转到旧页面。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@SpringJUnitWebConfig
@MockitoBean(types = {JdbcSecurityLedger.class, LedgerAuthorizations.class, OAuth2UserDetailsServiceManager.class,
        JwtDecoder.class, InHttpConfigurersAdapter.class, OnlineTokenService.class, SessionStoreAvailability.class})
class AuthLoginRetirementTest {
    private static final String AUTHORIZE = "/oauth2/authorize";
    private static final String CLIENT = "test-client";
    private static final String CALLBACK = "https://client.example/callback";
    private static final String LOGOUT = "/logout";

    @MockitoBean
    private RegisteredClientRepository clients;
    private MockMvc mvc;

    @BeforeEach
    void setup(@Autowired WebApplicationContext context) {
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    @Test
    void retiredAndDefaultLoginPagesAreProtectedAndFormHasNoCsrfExemption() throws Exception {
        for (String path : new String[]{"/oauth2/login", "/login"}) {
            mvc.perform(get(path).accept(MediaType.TEXT_HTML))
                    .andExpect(status().isUnauthorized()).andExpect(header().doesNotExist(HttpHeaders.LOCATION));
        }
        mvc.perform(post("/oauth2/form").contentType(MediaType.APPLICATION_FORM_URLENCODED))
                .andExpect(status().isForbidden()).andExpect(header().doesNotExist(HttpHeaders.LOCATION));
    }

    @Test
    void authorizationWithoutPreauthorizationDoesNotStartLoginOrSaveRequest() throws Exception {
        when(clients.findByClientId(CLIENT)).thenReturn(RegisteredClient.withId(CLIENT).clientId(CLIENT)
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).redirectUri(CALLBACK).build());
        var result = mvc.perform(get(AUTHORIZE).accept(MediaType.TEXT_HTML)
                        .queryParam("client_id", CLIENT).queryParam("response_type", "code")
                        .queryParam("redirect_uri", CALLBACK))
                .andExpect(status().isUnauthorized()).andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andReturn();
        assertNull(result.getRequest().getSession(false));
    }

    @Test
    void malformedAuthorizationRequestStillReturnsProtocolError() throws Exception {
        mvc.perform(get(AUTHORIZE).queryParam("response_type", "code"))
                .andExpect(status().isBadRequest()).andExpect(header().doesNotExist(HttpHeaders.LOCATION));
    }

    @Test
    void logoutClearsCookieWithoutLoginRedirect() throws Exception {
        mvc.perform(post(LOGOUT)).andExpect(status().isOk())
                .andExpect(cookie().maxAge(CookieUtil.SESSION_ID_NAME, 0))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION));
    }

    /**
     * <p>加载实际授权与资源配置，隔离数据库、用户服务和令牌存储。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    @Import({AuthorizationServerConfig.class, LedgerPreAuthorizationSessions.class, TenantHttpConfigurer.class})
    static class SecurityFixture {
        @Bean
        InOAuth2AuthProperties properties() {
            var properties = new InOAuth2AuthProperties();
            properties.setIssuer("https://auth.example");
            return properties;
        }

        @Bean
        PermitResolver permitResolver(WebApplicationContext context) {
            var properties = new InOAuth2ResourceProperties();
            properties.addPublic(LOGOUT + ",*");
            return new PermitResolver(context, properties);
        }
    }
}
