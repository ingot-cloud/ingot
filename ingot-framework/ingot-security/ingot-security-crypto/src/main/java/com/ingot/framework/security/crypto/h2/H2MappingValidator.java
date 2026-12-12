package com.ingot.framework.security.crypto.h2;

import java.io.InputStream;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionStage;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.ResolvableType;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpEntity;
import org.springframework.http.MediaType;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * <p>启动时拒绝无法由 h2 过滤器整包处理的上传、下载和流式映射。</p>
 * @author jy
 * @since 1.0.0
 */
@RequiredArgsConstructor
public final class H2MappingValidator implements SmartInitializingSingleton {
    private static final MediaType WIRE = MediaType.parseMediaType(RequestContext.CONTENT_TYPE);
    private final ObjectProvider<RequestMappingHandlerMapping> mappings;

    /** 使用 MVC 合并类和方法注解后的映射，与运行时采用相同的标记判断。 */
    @Override
    public void afterSingletonsInstantiated() {
        mappings.orderedStream().forEach(mapping -> mapping.getHandlerMethods().forEach(this::validate));
    }

    private void validate(RequestMappingInfo mapping, HandlerMethod handler) {
        if (!H2TransportFilter.isMarked(handler)) {
            return;
        }
        boolean unsupported = mapping.getConsumesCondition().getConsumableMediaTypes().stream()
                .anyMatch(type -> !type.isCompatibleWith(WIRE))
                || mapping.getProducesCondition().getProducibleMediaTypes().stream()
                .anyMatch(type -> !type.isCompatibleWith(MediaType.APPLICATION_JSON) && !type.isCompatibleWith(WIRE));
        if (unsupported || streaming(ResolvableType.forMethodParameter(handler.getReturnType()))) {
            throw new IllegalStateException("h2 不支持该媒体类型或返回类型 " + handler);
        }
        for (var parameter : handler.getMethodParameters()) {
            Class<?> type = parameter.getParameterType();
            if (MultipartFile.class.isAssignableFrom(type) || jakarta.servlet.http.Part.class.isAssignableFrom(type)
                    || parameter.hasParameterAnnotation(org.springframework.web.bind.annotation.RequestPart.class)) {
                throw new IllegalStateException("h2 不支持分段上传 " + handler);
            }
        }
    }

    private static boolean streaming(ResolvableType result) {
        Class<?> type = result.resolve(Object.class);
        if (HttpEntity.class.isAssignableFrom(type) || Callable.class.isAssignableFrom(type)
                || CompletionStage.class.isAssignableFrom(type) || DeferredResult.class.isAssignableFrom(type)) {
            return streaming(result.getGeneric(0));
        }
        return StreamingResponseBody.class.isAssignableFrom(type) || ResponseBodyEmitter.class.isAssignableFrom(type)
                || Resource.class.isAssignableFrom(type) || InputStream.class.isAssignableFrom(type) || type == byte[].class;
    }
}
