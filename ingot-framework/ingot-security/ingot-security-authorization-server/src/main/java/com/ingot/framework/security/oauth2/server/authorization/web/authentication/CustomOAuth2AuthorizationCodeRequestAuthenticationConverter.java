package com.ingot.framework.security.oauth2.server.authorization.web.authentication;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.ArrayUtil;
import cn.hutool.core.util.StrUtil;
import com.ingot.framework.commons.constants.InOAuth2ParameterNames;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.commons.utils.ErrorUtil;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.authentication.AuthenticatedMemberBinder;
import com.ingot.framework.security.oauth2.server.authorization.authentication.OAuth2PreAuthorizationCodeRequestAuthenticationToken;
import com.ingot.framework.security.utils.SecurityUtils;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.endpoint.PkceParameterNames;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationException;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.web.authentication.OAuth2AuthorizationCodeRequestAuthenticationConverter;
import org.springframework.security.web.authentication.AuthenticationConverter;
import org.springframework.util.MultiValueMap;

/**
 * <p>
 * Description : 自定义授权码请求 {@link AuthenticationConverter}.
 * </p>
 * <p>
 * Author : wangchao.
 * </p>
 * <p>
 * Date : 2023/9/9.
 * </p>
 * <p>
 * Time : 10:58 AM.
 * </p>
 */
public class CustomOAuth2AuthorizationCodeRequestAuthenticationConverter implements AuthenticationConverter {

    private final OAuth2AuthorizationCodeRequestAuthenticationConverter converter = new OAuth2AuthorizationCodeRequestAuthenticationConverter();

    private final AuthenticatedMemberBinder memberBinder;

    /**
     * 不在转换器内绑定成员，签发阶段再绑定。
     */
    public CustomOAuth2AuthorizationCodeRequestAuthenticationConverter() {
        this(null);
    }

    /**
     * 使用成员绑定器在选定租户后替换预授权用户。
     * @param memberBinder 选定租户后绑定成员；为空时推迟到签发阶段绑定
     */
    public CustomOAuth2AuthorizationCodeRequestAuthenticationConverter(AuthenticatedMemberBinder memberBinder) {
        this.memberBinder = memberBinder;
    }

    /** 未建立预授权时沿用协议的匿名主体，交给安全链处理登录要求。 */
    @Override
    public Authentication convert(HttpServletRequest request) {
        Authentication principal = SecurityContextHolder.getContext().getAuthentication();
        if (principal == null) {
            return converter.convert(request);
        }
        if (principal instanceof OAuth2PreAuthorizationCodeRequestAuthenticationToken token) {
            principal = requiredCheck(request, token);
        }

        Authentication finalOPrincipal = principal;

        OAuth2AuthorizationCodeRequestAuthenticationToken token = (OAuth2AuthorizationCodeRequestAuthenticationToken) converter
            .convert(request);

        Map<String, Object> additionalParameters = new HashMap<>(token.getAdditionalParameters());
        // 如果没有传递method，默认使用S256
        if (!additionalParameters.containsKey(PkceParameterNames.CODE_CHALLENGE_METHOD)) {
            additionalParameters.put(PkceParameterNames.CODE_CHALLENGE_METHOD, "S256");
        }
        additionalParameters.put(InOAuth2ParameterNames.SESSION_ID, SecurityUtils.getSessionId(request));

        return ErrorUtil.tryOrThrow(
                () -> new OAuth2AuthorizationCodeRequestAuthenticationToken(token.getAuthorizationUri(),
                        token.getClientId(), finalOPrincipal, token.getRedirectUri(), token.getState(),
                        token.getScopes(), additionalParameters),
                e -> createError(OAuth2ErrorCodes.INVALID_REQUEST, e));
    }

    private Authentication requiredCheck(HttpServletRequest request,
            OAuth2PreAuthorizationCodeRequestAuthenticationToken token) {
        if (token.getAuthenticationExpiresAt() <= java.time.Instant.now().getEpochSecond()) {
            OAuth2Error error = new OAuth2Error(OAuth2ErrorCodes.INVALID_GRANT, "预授权已过期", null);
            throw new OAuth2AuthorizationCodeRequestAuthenticationException(error, null);
        }
        if (isPlatformContext(token)) {
            String tenant = request.getParameter(InOAuth2ParameterNames.TENANT);
            if (StrUtil.isNotEmpty(tenant)) {
                throwError(InOAuth2ParameterNames.TENANT);
            }
            MultiValueMap<String, String> parameters = OAuth2EndpointUtils.getParameters(request);
            Map<String, Object> additional = copyValidatedAdditionalParameters(token, parameters);
            return new OAuth2PreAuthorizationCodeRequestAuthenticationToken(token.getPrincipal(), additional,
                    token.getAllowList(), token.getTimeToLive(), token.getAuthenticationExpiresAt());
        }

        String tenant = request.getParameter(InOAuth2ParameterNames.TENANT);
        if (StrUtil.isEmpty(tenant)) {
            throwError(InOAuth2ParameterNames.TENANT);
        }
        if (token.getAllowList().stream().noneMatch(item -> StrUtil.equals(item.getId(), tenant))) {
            throwError(InOAuth2ParameterNames.TENANT);
        }

        MultiValueMap<String, String> parameters = OAuth2EndpointUtils.getParameters(request);
        Map<String, Object> newAdditionalParameters = copyValidatedAdditionalParameters(token, parameters);
        newAdditionalParameters.put(InOAuth2ParameterNames.TENANT, tenant);
        Object principal = bindTenantMember(token.getPrincipal(), tenant);
        return new OAuth2PreAuthorizationCodeRequestAuthenticationToken(principal, newAdditionalParameters,
                token.getAllowList(), token.getTimeToLive(), token.getAuthenticationExpiresAt());
    }

    private Object bindTenantMember(Object principal, String tenant) {
        if (memberBinder == null || !(principal instanceof InUser user) || user.getAuthorizationContext() != null
                || UserTypeEnum.getEnum(user.getUserType()) != UserTypeEnum.ADMIN) {
            return principal;
        }
        try {
            return memberBinder.bindSelectedTenant(user, tenant);
        }
        catch (OAuth2AuthenticationException exception) {
            throwError(InOAuth2ParameterNames.TENANT);
            throw exception;
        }
    }

    private static boolean isPlatformContext(OAuth2PreAuthorizationCodeRequestAuthenticationToken token) {
        if (token.getPrincipal() instanceof InUser user && user.getAuthorizationContext() != null) {
            return user.getAuthorizationContext().domain() == AuthorizationDomain.PLATFORM;
        }
        return false;
    }

    private static Map<String, Object> copyValidatedAdditionalParameters(
            OAuth2PreAuthorizationCodeRequestAuthenticationToken token, MultiValueMap<String, String> parameters) {
        Map<String, Object> additionalParameters = token.getAdditionalParameters();
        additionalParameters.forEach((key, value) -> {
            List<String> requestValues = parameters.get(key);
            if (CollUtil.isEmpty(requestValues)) {
                throwError(key);
            }
            if (value.getClass().isArray()
                    && !ArrayUtil.equals(ArrayUtil.toArray(requestValues, String.class), value)) {
                throwError(key);
            }
            if (!StrUtil.equals(requestValues.get(0), String.valueOf(value))) {
                throwError(key);
            }
        });

        Map<String, Object> newAdditionalParameters = new HashMap<>(additionalParameters);
        return newAdditionalParameters;
    }

    private static void throwError(String parameterName) {
        OAuth2Error error = new OAuth2Error(OAuth2ErrorCodes.INVALID_REQUEST, "OAuth 2.0 Parameter: " + parameterName,
                null);
        throw new OAuth2AuthorizationCodeRequestAuthenticationException(error, null);
    }

    private static OAuth2AuthorizationCodeRequestAuthenticationException createError(String message, Throwable cause) {
        OAuth2Error error = new OAuth2Error(OAuth2ErrorCodes.INVALID_REQUEST, message, null);
        return new OAuth2AuthorizationCodeRequestAuthenticationException(error, cause, null);
    }

}
