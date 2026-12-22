package com.ingot.framework.security.file;

import java.util.Set;
import com.ingot.framework.commons.constants.ServiceNameConstants;
import com.ingot.framework.commons.model.bff.FileWork;
import org.springframework.beans.factory.annotation.Value;
import jakarta.servlet.Filter;
import jakarta.servlet.http.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.*;

/** 来源端独立连接池和监听。数字签名、防重放、在线 AT 与资源检查仍由原有处理链执行。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ingot.file-isolation.enabled", havingValue = "true")
@Import({FileIsolation.class,FilePools.class})
@EnableConfigurationProperties(FileIsolation.Limits.class)
public class FileReceiver {
    private static final String SNAPSHOT = "/inner/authorization/snapshot";
    public static final Set<String> IAM_READS = Set.of(SNAPSHOT, "/inner/authorization/v2/evaluate",
            "/inner/tenant/detailsList");
    private static final String ROOT="/inner/file/v1/";
    private static final Set<String> PATHS=Set.of("app/status","uploads/check","uploads/register","uploads/resolve",
            "access/batch","management/check","metadata/scope","references/check","artifacts/resolve","shares/authority");

    @Bean WebServerFactoryCustomizer<TomcatServletWebServerFactory> sourceListener(FileChannels channels,FileIsolation.Limits limits) {
        return channels.listeners(false,Math.min(128,limits.requests().file()+2));
    }

    @Bean FileAdmission fileAdmission(FileIsolation.Limits limits) {
        return new FileAdmission(limits.requests().file());
    }

    @Bean FilterRegistrationBean<Filter> sourceReceiver(FileChannels channels, FileAdmission admission,
            @Value("${spring.application.name:}") String service,
            @Value("${ingot.file-isolation.member-peer-sha256:}") String member) {
        boolean iam = ServiceNameConstants.IAM_SERVICE.equals(service);
        if (iam && (!member.matches("[a-f0-9]{64}") || member.equals(channels.peerSha256())))
            throw new IllegalArgumentException("Expected a distinct Member certificate for IAM file reads");
        var bean = new FilterRegistrationBean<Filter>();
        bean.setOrder(Integer.MIN_VALUE + 10);
        bean.setFilter((req,res,chain)->{
            var request=(HttpServletRequest)req;
            var response=(HttpServletResponse)res;
            var uri=request.getRequestURI();
            boolean dedicated=request.getLocalPort()==channels.controlPort();
            boolean nested = iam && IAM_READS.contains(uri);
            if (!dedicated && nested && request.getHeader(FileWork.DEADLINE) != null) {
                response.setStatus(403);
                return;
            }
            if (!dedicated && !uri.startsWith(ROOT) && !request.getServletPath().startsWith(ROOT)) {
                chain.doFilter(req,res);
                return;
            }
            boolean source = uri.startsWith(ROOT) && PATHS.contains(uri.substring(ROOT.length()));
            if (!dedicated || !(source || nested)
                    || !uri.equals(request.getServletPath()) || !"POST".equals(request.getMethod())
                    || request.getQueryString()!=null || request.getContentLengthLong()<=0 || request.getContentLengthLong()>65536
                    || (nested && request.getHeader(FileWork.DEADLINE) == null)
                    || !((source || SNAPSHOT.equals(uri)) && channels.trusted(request, channels.controlPort())
                    || nested && channels.trusted(request, channels.controlPort(), member))) {
                response.setStatus(403);
                return;
            }
            admission.run(request,response,chain);
        });
        return bean;
    }
}
