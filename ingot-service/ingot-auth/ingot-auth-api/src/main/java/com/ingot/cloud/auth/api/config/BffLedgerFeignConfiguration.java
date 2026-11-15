package com.ingot.cloud.auth.api.config;

import java.time.Instant;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.commons.model.bff.BffLedgerCommand;
import com.ingot.framework.commons.utils.SessionAuthoritySignature;
import feign.Logger;
import feign.RequestInterceptor;
import feign.Retryer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;

/**
 * <p>账本命令使用独立服务签名、禁止凭据日志及自动重放写请求。</p>
 * @author jy
 * @since 1.0.0
 */
public class BffLedgerFeignConfiguration {
    /** 按编码后的实际DTO签名，不能仅依赖Inside标识。 */
    @Bean
    RequestInterceptor ledgerSignature(@Value("${ingot.security.session-authority.client-id}") String keyId,
            @Value("${ingot.security.session-authority.client-secret}") String secret) {
        return template -> {
            String signedAt = Instant.now().toString();
            var body = SessionAuthoritySignature.decode(template.body(), BffLedgerCommand.class);
            template.header(SessionAuthorityConstants.KEY_ID_HEADER, keyId);
            template.header(SessionAuthorityConstants.SIGNED_AT_HEADER, signedAt);
            template.header(SessionAuthorityConstants.SIGNATURE_HEADER,
                    SessionAuthoritySignature.sign(secret, keyId, signedAt, template.method(), template.path(), body));
        };
    }
    /** 不输出Cookie/token载荷。 */
    @Bean Logger.Level ledgerLoggerLevel() { return Logger.Level.NONE; }
    /** 写请求超时由原事务查询确认，Feign不自动重放。 */
    @Bean Retryer ledgerRetryer() { return Retryer.NEVER_RETRY; }
    /** 空正文401仍是身份拒绝，不能被通用解码器误作503。 */
    @Bean feign.codec.ErrorDecoder ledgerErrorDecoder() { return new BffAuthorityErrorDecoder(); }
}
