package com.ingot.framework.security.config.annotation.web.configuration;

import java.time.Duration;
import java.util.List;

import com.ingot.framework.security.config.annotation.web.configurers.InHttpConfigurersAdapter;
import com.ingot.framework.security.config.annotation.web.configurers.oauth2.server.resource.InTokenAuthConfigurer;
import com.ingot.framework.security.config.annotation.web.configurers.oauth2.server.resource.OAuth2InnerResourceConfigurer;
import com.ingot.framework.security.core.identity.DefaultUserIdentityResolver;
import com.ingot.framework.security.core.identity.DefaultUserIdentityService;
import com.ingot.framework.security.core.identity.UserIdentityResolver;
import com.ingot.framework.security.core.identity.UserIdentityService;
import com.ingot.framework.security.core.identity.social.DefaultUserSocialResolver;
import com.ingot.framework.security.core.identity.social.DefaultUserSocialService;
import com.ingot.framework.security.core.identity.social.UserSocialResolver;
import com.ingot.framework.security.core.identity.social.UserSocialService;
import com.ingot.framework.security.core.InSecurityProperties;
import com.ingot.framework.security.core.tenantdetails.DefaultTenantDetailsService;
import com.ingot.framework.security.core.tenantdetails.RemoteTenantDetailsService;
import com.ingot.framework.security.core.tenantdetails.TenantDetailsService;
import com.ingot.framework.security.core.userdetails.*;
import com.ingot.framework.security.oauth2.core.InOAuth2ResourceProperties;
import com.ingot.framework.security.oauth2.core.PermitResolver;
import com.ingot.framework.security.oauth2.server.authorization.OnlineTokenService;
import com.ingot.framework.security.oauth2.server.authorization.RedisOnlineTokenService;
import com.ingot.framework.security.oauth2.server.authorization.SessionStoreAvailability;
import com.ingot.framework.security.oauth2.server.resource.access.expression.InSecurityExpression;
import com.ingot.framework.security.web.ClientContextAwareFilter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.authentication.dao.AbstractUserDetailsAuthenticationProvider;
import org.springframework.beans.factory.ObjectProvider;
import com.ingot.framework.security.oauth2.server.resource.access.expression.TrustedAuthoritySource;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.annotation.AnnotationTemplateExpressionDefaults;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.context.WebApplicationContext;

import static org.springframework.core.Ordered.HIGHEST_PRECEDENCE;

/**
 * <p>Description  : IngotOAuth2ResourceServerConfiguration.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2021/9/15.</p>
 * <p>Time         : 2:37 下午.</p>
 */
@Slf4j
@EnableWebSecurity
@EnableMethodSecurity
@Import(SessionStoreMetricsConfiguration.class)
@Configuration(proxyBeanMethods = false)
@org.springframework.boot.context.properties.EnableConfigurationProperties(com.ingot.framework.commons.model.bff.SessionAuthorityClientProperties.class)
public class InOAuth2ResourceServerConfiguration {

    public static final String SECURITY_FILTER_CHAIN_NAME = "resourceServerSecurityFilterChain";

    /**
     * 装配资源认证、在线会话及强制改密门禁。
     * @param httpConfigurersAdapter 业务安全配置
     * @param permitResolver 公开及精确改密端点解析
     * @param onlineTokenService 在线会话
     * @param sessionStoreAvailability 会话存储可用性
     * @param trustedAuthorities 即时账号状态来源；IAM 身份缺少来源时拒绝
     * @param http 安全构建器
     * @throws Exception 配置失败
     */
    public static void applyDefaultSecurity(InHttpConfigurersAdapter httpConfigurersAdapter,
                                            PermitResolver permitResolver,
                                            OnlineTokenService onlineTokenService,
                                            SessionStoreAvailability sessionStoreAvailability,
                                            ObjectProvider<TrustedAuthoritySource> trustedAuthorities,
                                            HttpSecurity http) throws Exception {
        if (httpConfigurersAdapter != null) {
            httpConfigurersAdapter.apply(http);
        }
        http.authorizeHttpRequests(authorizeRequests -> {
                    permitResolver.permitAllPublic(authorizeRequests);
                    authorizeRequests.anyRequest().authenticated();
                })
                .csrf(csrf -> csrf.ignoringRequestMatchers(permitResolver.publicRequestMatcher()))
                .oauth2ResourceServer(new OAuth2ResourceServerCustomizer(
                        permitResolver, onlineTokenService, sessionStoreAvailability))
                .with(new InTokenAuthConfigurer(permitResolver.publicRequestMatcher(),
                        permitResolver.passwordChangeRequestMatcher(), trustedAuthorities),
                        Customizer.withDefaults());
        http.addFilterBefore(new ClientContextAwareFilter(), UsernamePasswordAuthenticationFilter.class);
    }

    @Bean(SECURITY_FILTER_CHAIN_NAME)
    @ConditionalOnMissingBean(name = {SECURITY_FILTER_CHAIN_NAME})
    public SecurityFilterChain resourceServerSecurityFilterChain(InHttpConfigurersAdapter httpConfigurersAdapter,
                                                                 PermitResolver permitResolver,
                                                                 OnlineTokenService onlineTokenService,
                                                                 SessionStoreAvailability sessionStoreAvailability,
                                                                 ObjectProvider<TrustedAuthoritySource> trustedAuthorities,
                                                                 HttpSecurity http) throws Exception {
        applyDefaultSecurity(httpConfigurersAdapter, permitResolver,
                onlineTokenService, sessionStoreAvailability, trustedAuthorities, http);
        return http.build();
    }

    @Bean
    @Order(HIGHEST_PRECEDENCE + 10)
    public SecurityFilterChain innerResourceSecurityFilterChain(InHttpConfigurersAdapter httpConfigurersAdapter,
                                                                PermitResolver permitResolver,
                                                                HttpSecurity http) throws Exception {
        if (httpConfigurersAdapter != null) {
            httpConfigurersAdapter.apply(http);
        }

        OAuth2InnerResourceConfigurer innerResourceConfigurer =
                new OAuth2InnerResourceConfigurer(permitResolver);
        RequestMatcher endpointsMatcher = innerResourceConfigurer
                .getRequestMatcher();

        http.securityMatcher(endpointsMatcher)
                .authorizeHttpRequests(authorizeRequests -> {
                    permitResolver.permitAllInner(authorizeRequests);
                    authorizeRequests.anyRequest().authenticated();
                })
                .csrf(csrf -> csrf.ignoringRequestMatchers(endpointsMatcher))
                .with(innerResourceConfigurer, Customizer.withDefaults());
        return http.build();
    }

    /**
     * 由于注入了多个{@link UserDetailsService}，为了保证
     * {@link AbstractUserDetailsAuthenticationProvider}可用，增加如下配置
     */
    @Bean
    public InitializeUserDetailsBeanManagerConfigurer customInitializeUserDetailsBeanManagerConfigurer(
            ApplicationContext context) {
        return new InitializeUserDetailsBeanManagerConfigurer(context);
    }

    /**
     * 如果注入多个 {@link UserDetailsService}，{@link InitializeUserDetailsBeanManagerConfigurer}
     * 默认使用该 {@link UserDetailsService}
     */
    @Primary
    @Bean
    @ConditionalOnBean(RemoteUserDetailsService.class)
    @ConditionalOnMissingBean(UserDetailsService.class)
    public OAuth2UserDetailsService primaryUserDetailsService(List<RemoteUserDetailsService> remoteUserDetailsServices) {
        return new RemoteOAuth2UserDetailsService(remoteUserDetailsServices);
    }

    @Bean
    @ConditionalOnBean(OAuth2UserDetailsService.class)
    @ConditionalOnMissingBean(OAuth2UserDetailsServiceManager.class)
    public OAuth2UserDetailsServiceManager userDetailsServiceManager(List<UserDetailsService> userDetailsServices) {
        return new DefaultOAuth2UserDetailsServiceManager(userDetailsServices);
    }

    @Bean
    @ConditionalOnBean(RemoteTenantDetailsService.class)
    @ConditionalOnMissingBean(TenantDetailsService.class)
    public TenantDetailsService tenantDetailsService(RemoteTenantDetailsService remoteTenantDetailsService) {
        return new DefaultTenantDetailsService(remoteTenantDetailsService);
    }

    /**
     * OnlineTokenService - 在线会话存储
     * 会话是在线态的唯一权威来源，支持单会话约束与强制下线
     */
    @Bean
    @ConditionalOnMissingBean(OnlineTokenService.class)
    public OnlineTokenService onlineTokenService(com.ingot.framework.commons.model.bff.SessionAuthorityClientProperties properties,
            org.springframework.beans.factory.ObjectProvider<com.ingot.framework.security.file.FileIsolation.Transport> transport) {
        return new com.ingot.framework.security.oauth2.server.authorization.RemoteSessionAuthority(properties,transport.getIfAvailable());
    }

    /**
     * 会话存储可用性哨兵 - Redis 故障时的有界宽限
     */
    @Bean
    @ConditionalOnMissingBean(SessionStoreAvailability.class)
    public SessionStoreAvailability sessionStoreAvailability(InSecurityProperties properties) {
        Duration grace = properties.getSession().getStoreUnavailableGrace();
        log.info("[InOAuth2ResourceServerConfiguration] Creating SessionStoreAvailability, grace={}", grace);
        return new SessionStoreAvailability(grace);
    }

    @Bean
    public PermitResolver permitResolver(WebApplicationContext context,
                                         InOAuth2ResourceProperties inOAuth2ResourceProperties) {
        return new PermitResolver(context, inOAuth2ResourceProperties);
    }

    @Bean("ingot")
    public InSecurityExpression ingotSecurityExpression(
            org.springframework.beans.factory.ObjectProvider<com.ingot.framework.security.oauth2.server.resource.access.expression.TrustedAuthoritySource> trusted) {
        return new InSecurityExpression(trusted);
    }

    /**
     * 支持自定义权限表达式
     *
     * @return {@link AnnotationTemplateExpressionDefaults }
     */
    @Bean
    public AnnotationTemplateExpressionDefaults prePostTemplateDefaults() {
        return new AnnotationTemplateExpressionDefaults();
    }

    @Bean
    @ConditionalOnMissingBean(UserIdentityService.class)
    public UserIdentityService userIdentityService(List<UserIdentityResolver> resolvers) {
        return new DefaultUserIdentityService(resolvers);
    }

    @Bean
    @ConditionalOnMissingBean(UserSocialService.class)
    public UserSocialService socialResolverService(List<UserSocialResolver<?>> resolvers) {
        return new DefaultUserSocialService(resolvers);
    }

    @Bean
    @ConditionalOnMissingBean(UserSocialResolver.class)
    public UserSocialResolver<?> userSocialResolver() {
        return new DefaultUserSocialResolver();
    }

    @Bean
    @ConditionalOnMissingBean(UserIdentityResolver.class)
    public UserIdentityResolver userIdentityResolver() {
        return new DefaultUserIdentityResolver();
    }
}
