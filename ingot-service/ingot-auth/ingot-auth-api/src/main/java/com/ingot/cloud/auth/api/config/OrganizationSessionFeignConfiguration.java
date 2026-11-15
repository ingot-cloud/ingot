package com.ingot.cloud.auth.api.config;

import java.time.Instant;
import com.ingot.cloud.auth.api.model.dto.*;
import com.ingot.cloud.auth.api.rpc.RemoteOrganizationSessionService;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.commons.utils.SessionAuthoritySignature;
import feign.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;

/**
 * <p>组织候选及签发同样要求独立服务签名，禁止Inside头替代调用者认证。</p>
 * @author jy
 * @since 1.0.0
 */
public class OrganizationSessionFeignConfiguration {
    /** 签名规范化后的已知DTO，与服务端使用相同类型和精确路径。 */
    @Bean RequestInterceptor organizationSessionSignature(@Value("${ingot.security.session-authority.client-id}") String keyId,
            @Value("${ingot.security.session-authority.client-secret}") String secret) {
        return template -> {
            String path = template.path();
            Class<?> type = RemoteOrganizationSessionService.VERIFY.equals(path) ? TenantSessionProof.class
                    : RemoteOrganizationSessionService.QUERY.equals(path) ? TenantOrganizationRequest.class : TenantSwitchIssueRequest.class;
            Object body = SessionAuthoritySignature.decode(template.body(), type);
            String at = Instant.now().toString();
            template.header(SessionAuthorityConstants.KEY_ID_HEADER, keyId);
            template.header(SessionAuthorityConstants.SIGNED_AT_HEADER, at);
            template.header(SessionAuthorityConstants.SIGNATURE_HEADER, SessionAuthoritySignature.sign(secret, keyId, at, template.method(), path, body));
        };
    }
    /** 组织签发请求及响应包含凭据，禁止Feign日志。 */
    @Bean Logger.Level organizationSessionLoggerLevel() { return Logger.Level.NONE; }
    /** 超时只能查询原结果，不能自动重放签发。 */
    @Bean Retryer organizationSessionRetryer() { return Retryer.NEVER_RETRY; }
    /** 组织校验与账本命令保持同一HTTP拒绝语义。 */
    @Bean feign.codec.ErrorDecoder organizationSessionErrorDecoder() { return new BffAuthorityErrorDecoder(); }
}
