package com.ingot.framework.security.core.userdetails;

import java.io.Serial;

import org.springframework.security.authentication.CredentialsExpiredException;

/**
 * <p>标记由框架文案解析器生成、可在认证失败响应中公开的凭证过期提示。</p>
 *
 * <p>只承载 {@link CredentialExpirationMessageResolver} 解析的用户提示，不能包装内部异常或远端原始消息。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class UserFacingCredentialsExpiredException extends CredentialsExpiredException {
    @Serial
    private static final long serialVersionUID = 1L;

    /** 保存面向用户的纯文本，继续按凭证过期异常阻断认证。 */
    public UserFacingCredentialsExpiredException(String message) {
        super(message);
    }
}
