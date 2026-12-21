package com.ingot.framework.feign.codec;

import java.io.IOException;
import java.util.HashMap;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.feign.exception.InFeignException;
import feign.Response;
import feign.codec.ErrorDecoder;
import lombok.extern.slf4j.Slf4j;

/**
 * <p>Description  : Feign Error Decoder.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2020/12/31.</p>
 * <p>Time         : 5:23 下午.</p>
 */
@Slf4j
public class InErrorDecoder implements ErrorDecoder {
    private final ErrorDecoder defaultErrorDecoder = new ErrorDecoder.Default();

    /** 保留现有R错误码解码，日志不记录下游正文或解析异常中的原始内容。 */
    @SuppressWarnings("rawtypes")
    @Override
    public Exception decode(String methodKey, Response response) {
        if (response.body() == null) return defaultErrorDecoder.decode(methodKey, response);
        ObjectMapper mapper = new ObjectMapper();
        log.debug("IngotErrorDecoder - decode, methodKey={}, status={}", methodKey, response.status());
        try {
            HashMap map = mapper.readValue(response.body().asInputStream(), HashMap.class);
            String code = (String) map.get(R.CODE);
            String message = (String) map.get(R.MESSAGE);
            return new InFeignException(code, message);
        } catch (IOException e) {
            log.warn("IngotErrorDecoder - unavailable response, methodKey={}, status={}, type={}",
                    methodKey, response.status(), e.getClass().getSimpleName());
        }
        return defaultErrorDecoder.decode(methodKey, response);
    }
}
