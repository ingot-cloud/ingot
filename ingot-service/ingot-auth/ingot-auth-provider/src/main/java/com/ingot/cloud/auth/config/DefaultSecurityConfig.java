package com.ingot.cloud.auth.config;

import com.ingot.cloud.auth.service.biz.impl.DefaultMemberRemoteUserDetailsService;
import com.ingot.cloud.auth.service.biz.impl.DefaultIamRemoteUserDetailsService;
import com.ingot.cloud.auth.service.biz.impl.DefaultRemoteTenantDetailsService;
import com.ingot.cloud.member.api.rpc.RemoteMemberUserDetailsService;
import com.ingot.cloud.iam.api.rpc.RemoteIamTenantDetailsService;
import com.ingot.cloud.iam.api.rpc.RemoteIamUserDetailsService;
import com.ingot.framework.security.core.tenantdetails.RemoteTenantDetailsService;
import com.ingot.framework.security.core.userdetails.RemoteUserDetailsService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * <p>Description  : DefaultSecurityConfig.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2021/9/6.</p>
 * <p>Time         : 11:16 上午.</p>
 */
@Configuration(proxyBeanMethods = false)
public class DefaultSecurityConfig {

    /** 直接重新读取IAM凭据，账号代次检查前后不能使用旧密码缓存。 */
    @Bean
    public RemoteUserDetailsService iamRemoteUserDetailsService(
            RemoteIamUserDetailsService remoteIamUserDetailsService) {
        return new DefaultIamRemoteUserDetailsService(remoteIamUserDetailsService);
    }

    /** Member凭据同样使用新鲜来源，避免预授权绕过撤销代次。 */
    @Bean
    public RemoteUserDetailsService memberRemoteUserDetailsService(
            RemoteMemberUserDetailsService remoteMemberUserDetailsService) {
        return new DefaultMemberRemoteUserDetailsService(remoteMemberUserDetailsService);
    }

    /** 查询租户基础资料，不承担用户身份放行。 */
    @Bean
    public RemoteTenantDetailsService remoteTenantDetailsService(RemoteIamTenantDetailsService remoteIamTenantDetailsService) {
        return new DefaultRemoteTenantDetailsService(remoteIamTenantDetailsService);
    }
}
