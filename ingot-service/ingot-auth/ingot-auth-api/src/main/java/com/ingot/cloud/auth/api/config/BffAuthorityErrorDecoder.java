package com.ingot.cloud.auth.api.config;

import com.ingot.framework.commons.model.bff.BffErrorCode;
import com.ingot.framework.feign.codec.InErrorDecoder;
import com.ingot.framework.feign.exception.InFeignException;
import feign.Response;
import feign.codec.ErrorDecoder;

/**
 * <p>保留权威端点的拒绝语义；JDK传输未交出401正文时仍拒绝身份，不将其误作存储故障。</p>
 * @author jy
 * @since 1.0.0
 */
public final class BffAuthorityErrorDecoder implements ErrorDecoder {
    private final ErrorDecoder delegate = new InErrorDecoder();

    /** 无法确认的其他响应保持不可用；不重放请求，不记录正文或异常中的凭据。 */
    @Override
    public Exception decode(String methodKey, Response response) {
        if (response.body() == null) {
            return failure(response.status() == BffErrorCode.TOKEN_INVALID.getHttpStatus()
                    ? BffErrorCode.TOKEN_INVALID : BffErrorCode.AUTH_UNAVAILABLE);
        }
        try {
            Exception decoded = delegate.decode(methodKey, response);
            return decoded instanceof InFeignException ? decoded : failure(BffErrorCode.AUTH_UNAVAILABLE);
        }
        catch (RuntimeException malformed) { return failure(BffErrorCode.AUTH_UNAVAILABLE); }
    }

    private InFeignException failure(BffErrorCode code) { return new InFeignException(code.getCode(), code.getText()); }
}
