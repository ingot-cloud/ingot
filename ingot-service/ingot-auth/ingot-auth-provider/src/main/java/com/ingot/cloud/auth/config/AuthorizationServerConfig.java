package com.ingot.cloud.auth.config;

import cn.hutool.core.collection.ListUtil;
import com.ingot.cloud.auth.client.InJdbcRegisteredClientRepository;
import com.ingot.cloud.auth.ledger.LedgerAuthorizations;
import com.ingot.cloud.auth.ledger.LedgerTokenRevocationProvider;
import com.ingot.framework.security.config.annotation.web.configuration.InOAuth2ResourceServerConfiguration;
import com.ingot.framework.security.config.annotation.web.configurers.InHttpConfigurersAdapter;
import com.ingot.framework.security.oauth2.core.InOAuth2AuthProperties;
import com.ingot.framework.security.oauth2.core.PermitResolver;
import com.ingot.framework.security.oauth2.server.authorization.OnlineTokenService;
import com.ingot.framework.security.oauth2.server.authorization.SessionStoreAvailability;
import com.ingot.framework.security.oauth2.server.authorization.config.annotation.web.configuration.InOAuth2AuthorizationServerConfiguration;
import com.ingot.framework.tenant.TenantHttpConfigurer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.ObjectProvider;
import com.ingot.framework.security.oauth2.server.resource.access.expression.TrustedAuthoritySource;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2TokenRevocationAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.config.annotation.web.configurers.OAuth2AuthorizationServerConfigurer;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.DelegatingSecurityContextRevokeRepository;

/**
 * <p>Description  : AuthServerConfiguration.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2021/9/6.</p>
 * <p>Time         : 11:07 上午.</p>
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@RequiredArgsConstructor
public class AuthorizationServerConfig {
    private final InOAuth2AuthProperties properties;
    private final com.ingot.cloud.auth.ledger.LedgerPreAuthorizationSessions preAuthorizationSessions;

    /** 授权协议使用持久预授权上下文及独立撤销事务，禁止从旧HttpSession或Redis恢复身份。 */
    @Bean(InOAuth2AuthorizationServerConfiguration.SECURITY_FILTER_CHAIN_NAME)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public SecurityFilterChain authorizationServerSecurityFilterChain(HttpSecurity http,
                                                                      TenantHttpConfigurer tenantHttpConfigurer,
                                                                      LedgerAuthorizations authorizations) throws Exception {
        InOAuth2AuthorizationServerConfiguration.applyDefaultSecurity(http);
        http.getConfigurer(OAuth2AuthorizationServerConfigurer.class).tokenRevocationEndpoint(endpoint ->
                endpoint.authenticationProviders(providers -> providers.replaceAll(provider ->
                        provider instanceof OAuth2TokenRevocationAuthenticationProvider
                                ? new LedgerTokenRevocationProvider(authorizations) : provider)));
        tenantHttpConfigurer.configure(http);
        http.securityContext(new SecurityContextCustomizer(this.preAuthorizationSessions))
                .exceptionHandling(new ExceptionHandlingCustomizer(this.properties));
        return http.build();
    }

    /** 资源认证与表单会话共享已验证的持久上下文边界。 */
    @Bean(InOAuth2ResourceServerConfiguration.SECURITY_FILTER_CHAIN_NAME)
    @ConditionalOnMissingBean(name = {InOAuth2ResourceServerConfiguration.SECURITY_FILTER_CHAIN_NAME})
    public SecurityFilterChain resourceServerSecurityFilterChain(InHttpConfigurersAdapter httpConfigurersAdapter,
                                                                 PermitResolver permitResolver,
                                                                 OnlineTokenService onlineTokenService,
                                                                 SessionStoreAvailability sessionStoreAvailability,
                                                                 ObjectProvider<TrustedAuthoritySource> trustedAuthorities,
                                                                 HttpSecurity http) throws Exception {
        InOAuth2ResourceServerConfiguration.applyDefaultSecurity(httpConfigurersAdapter,
                permitResolver, onlineTokenService, sessionStoreAvailability, trustedAuthorities, http);
        http.securityContext(new SecurityContextCustomizer(this.preAuthorizationSessions))
                .csrf(new CsrfCustomizer(permitResolver))
                .formLogin(new FormLoginCustomizer())
                .logout(new LogoutCustomizer());
        return http.build();
    }

    /** OAuth客户端策略仍由注册库提供，正式身份由独立账本登记。 */
    @Bean
    public RegisteredClientRepository registeredClientRepository(JdbcTemplate jdbcTemplate) {
        return new InJdbcRegisteredClientRepository(jdbcTemplate);
    }

    /** 固定授权服务器签发者。 */
    @Bean
    public AuthorizationServerSettings providerSettings(InOAuth2AuthProperties properties) {
        return AuthorizationServerSettings.builder().issuer(properties.getIssuer()).build();
    }

}
