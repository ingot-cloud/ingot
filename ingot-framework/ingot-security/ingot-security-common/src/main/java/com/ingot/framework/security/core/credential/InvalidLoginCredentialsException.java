package com.ingot.framework.security.core.credential;

import java.io.Serial;

import org.springframework.security.authentication.BadCredentialsException;

/**
 * <p>标记密码登录时账号不存在或密码不匹配，两种情况共用同一公开提示。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class InvalidLoginCredentialsException extends BadCredentialsException {
    @Serial
    private static final long serialVersionUID = 1L;

    /** 保存内部诊断信息，认证失败处理器不得将其直接返回给用户。 */
    public InvalidLoginCredentialsException(String message) {
        super(message);
    }
}
