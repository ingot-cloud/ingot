package com.ingot.cloud.file;

import java.time.Clock;
import java.time.Instant;
import java.util.*;

import com.ingot.framework.commons.constants.HeaderConstants;
import com.ingot.framework.commons.model.bff.FileSession;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.file.FileActor;
import com.ingot.framework.security.core.context.SecurityAuthContext;
import com.ingot.framework.security.file.FileChannels;
import com.ingot.framework.security.oauth2.jwt.JwtClaimNamesExtension;
import com.ingot.framework.security.oauth2.server.resource.authentication.InJwtAuthenticationToken;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.*;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.*;

/** 注册入口和资源认证后的交叉核对。控制器不能凭 Cookie 中继单独执行。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ingot.file.enabled", havingValue = "true")
@Import({com.ingot.framework.security.file.FileIsolation.class,
        com.ingot.framework.file.FileIamChannel.Registration.class})
@EnableConfigurationProperties({FileChannels.class, FileChannels.Sites.class})
class FileEntryConfiguration implements WebMvcConfigurer, SmartInitializingSingleton {
    private final ObjectProvider<FilePoliciesAtEntry> policy;
    private final Set<String> appClients;
    private final ObjectProvider<BusinessSources> sources;

    FileEntryConfiguration(ObjectProvider<FilePoliciesAtEntry> policy, ObjectProvider<BusinessSources> sources,
            @Value("${ingot.file.app-clients:}") Set<String> appClients,
            @Value("${ingot.security.file-entry-policy-version:}") String policyVersion) {
        if (!"fc1-v1".equals(policyVersion)) throw new IllegalStateException("Missing shared file entry security policy");
        this.policy = policy;
        this.sources = sources;
        this.appClients = Set.copyOf(appClients);
    }

    @Bean static WebServerFactoryCustomizer<TomcatServletWebServerFactory> filePorts(FileChannels config) {
        return config.listeners(true);
    }

    @Bean static FilterRegistrationBean<FileEntry> fileEntry(FileChannels config, FileChannels.Sites sites,
            Transfers transfers, FileConfiguration.Settings settings, Clock clock,
            @Value("${ingot.security.session-authority.client-secret}") String key) throws Exception {
        var client = new FileSessionClient(config, clock, key, settings.edgeSecret());
        var bean = new FilterRegistrationBean<>(new FileEntry(config, sites, client, transfers));
        bean.setOrder(Integer.MIN_VALUE + 20);
        return bean;
    }

    /** 远程策略的 Feign 编解码依赖 MVC。待 MVC 装配完毕后，在接收请求前检查唯一必需的策略实现。 */
    @Override public void afterSingletonsInstantiated() {
        policy.getObject();
    }

    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
                    throws java.io.IOException {
                try {
                    if (!(request.getAttribute(FileEntry.CONTEXT) instanceof FileEntry.Context context))
                        throw new FileFailure(403,"ActionDenied");
                    if (!context.published()) match(request, context.session());
                    return policy.getObject().enforce(context, request, response);
                } catch (FileFailure failure) { FileEntry.reject(response, failure); }
                catch (RuntimeException failure) { FileEntry.reject(response, FileFailure.unavailable()); }
                return false;
            }
        }).addPathPatterns("/v1/**", FileEntry.CHECK, FileEntry.SHARED, "/inner/file/v1/public/**");
    }

    private void match(HttpServletRequest request, FileSession.Result result) {
        if (!(SecurityAuthContext.getAuthentication() instanceof InJwtAuthenticationToken token)
                || !token.isAuthenticated()) throw new FileFailure(401,"IdentityInvalid");
        var user = SecurityAuthContext.getUser();
        var jwt = token.getToken();
        var actor = FileActor.current();
        Instant until = FileActor.until();
        if (jwt.getAudience().size() != 1 || !jwt.getAudience().contains(user.getClientId())
                || !Objects.equals(request.getHeader(HeaderConstants.TENANT), actor.tenant()))
            throw new FileFailure(401,"IdentityInvalid");
        if (result == null) {
            FileFailure.access(UserTypeEnum.APP.getValue().equals(user.getUserType()) && appClients.contains(user.getClientId())
                    && actor.tenant() != null && user.getAuthorizationContext() == null);
            switch (FileSources.call(() -> sources.getObject().source("member").appStatus(actor))) {
                case ACTIVE -> { }
                case INVALID -> throw new FileFailure(401,"IdentityInvalid");
                case LOCKED -> throw new FileFailure(403,"ACCOUNT_LOCKED");
                case CHANGE_PASSWORD -> throw new FileFailure(403,"PasswordChangeRequired");
                case NO_TENANT -> throw new FileFailure(403,"ActionDenied");
                default -> throw FileFailure.unavailable();
            }
        } else {
            var binding = user.getMetaValue("sessionBinding", FileSession.Binding.class);
            if (!new FileSession.Binding(result.appId(), result.sessionGeneration(), result.contextVersion()).equals(binding)
                    || !result.domain().equals(actor.domain()) || !result.userType().equals(user.getUserType())
                    || !result.sid().equals(JwtClaimNamesExtension.getSid(jwt)) || !result.userId().equals(user.getId().toString())
                    || !result.userId().equals(actor.account()) || !result.clientId().equals(user.getClientId())
                    || !Objects.equals(result.tenantId(), actor.tenant())) throw FileFailure.unavailable();
            if (result.deadline().isBefore(until)) until = result.deadline();
        }
        if (!until.isAfter(Instant.now())) throw new FileFailure(401,"IdentityInvalid");
        request.setAttribute(FileEntry.UNTIL, until);
    }
}
