package com.ingot.cloud.auth.config;

import com.ingot.framework.commons.model.bff.FileSession;
import com.ingot.framework.commons.model.bff.FileWork;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * <p>专池部署的 Auth 入口约束。省略角色时保持原共享实例的接收链。</p>
 * @author jy
 * @since 1.0.0
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ingot.file-isolation.auth-role")
class AuthFileRoleConfiguration {

    /** 分离部署时一个实例只能承担一种入口角色。 */
    enum Role {
        /** 只处理业务流量，禁止文件请求占用业务池。 */
        BUSINESS,
        /** 仅通过文件专口服务，后续由 FileSessionAPI 校验证书、调用方和用途。 */
        FILE
    }

    /** 在业务端口禁用文件来源调用，在文件实例拒绝普通业务调用。 */
    @Bean
    FilterRegistrationBean<Filter> authFileRoleGuard(
            @Value("${ingot.file-isolation.auth-role}") Role role,
            @Value("${ingot.file-isolation.enabled:false}") boolean isolated,
            @Value("${ingot.file-channel.enabled:false}") boolean listener,
            @Value("${ingot.file-channel.control-port:0}") int control,
            @Value("${server.port:0}") int business,
            @Value("${server.address:}") String address,
            @Value("${spring.cloud.nacos.discovery.enabled:true}") boolean discovery) {
        if (role == null || listener != isolated || isolated != (role == Role.FILE)
                || isolated && (control <= 0 || control == business || discovery || !"127.0.0.1".equals(address))) {
            throw new IllegalStateException("Invalid Auth file receiver placement");
        }
        var guard = new FilterRegistrationBean<Filter>();
        guard.setOrder(Ordered.HIGHEST_PRECEDENCE + 9);
        guard.setFilter((req, res, chain) -> {
            var request = (HttpServletRequest) req;
            boolean denied = role == Role.FILE
                    ? request.getLocalPort() != control
                    : FileSession.PATH.equals(request.getRequestURI()) || FileSession.PATH.equals(request.getServletPath())
                            || request.getHeader(FileWork.DEADLINE) != null;
            if (denied) {
                ((HttpServletResponse) res).setStatus(HttpServletResponse.SC_FORBIDDEN);
                return;
            }
            chain.doFilter(req, res);
        });
        return guard;
    }
}
