package com.ingot.framework.commons.model.iam.extension;

import java.util.List;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import com.ingot.framework.commons.model.iam.*;

/**
 * <p>
 * v2只声明资源与操作，不允许替代用户身份。
 * </p>
 *
 * @param resource 服务器接入的资源
 * @param fresh 显式缩短读取缓存窗口至单次请求，不授予额外权限
 * @param actionCodes 精确操作编码
 * @author jy
 * @since 1.0.0
 */
public record AuthorizationRequest(@NotNull @Valid ResourceKey resource,
        @NotEmpty @Size(max = AuthorizationRequest.MAX_ACTIONS) List<@NotBlank String> actionCodes,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
        boolean fresh) {
    /** 默认沿用已注册操作的缓存语义。 */
    public AuthorizationRequest(ResourceKey resource, List<String> actionCodes) {
        this(resource, actionCodes, false);
    }

    /** 同一次资源求值的最大精确操作数。 */
    public static final int MAX_ACTIONS = 100;

    /**
     * 复制操作集合。
     */
    public AuthorizationRequest {
        actionCodes = actionCodes == null ? List.of() : List.copyOf(actionCodes);
    }
}
