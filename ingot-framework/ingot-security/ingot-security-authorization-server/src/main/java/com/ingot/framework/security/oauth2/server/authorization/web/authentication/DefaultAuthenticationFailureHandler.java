package com.ingot.framework.security.oauth2.server.authorization.web.authentication;

import java.io.IOException;

import cn.hutool.core.util.StrUtil;
import com.ingot.framework.commons.constants.HeaderConstants;
import com.ingot.framework.commons.constants.SecurityMutationConstants;
import com.ingot.framework.commons.constants.InOAuth2ParameterNames;
import com.ingot.framework.commons.model.common.AuthFailureDTO;
import com.ingot.framework.commons.model.event.LoginFailureEvent;
import com.ingot.framework.commons.model.status.BaseErrorCode;
import com.ingot.framework.commons.utils.DateUtil;
import com.ingot.framework.commons.utils.WebUtil;
import com.ingot.framework.core.context.SpringContextHolder;
import com.ingot.framework.security.core.credential.InvalidLoginCredentialsException;
import com.ingot.framework.security.core.userdetails.UserFacingCredentialsExpiredException;
import com.ingot.framework.security.oauth2.server.authorization.http.converter.CustomOAuth2ErrorConverter;
import com.ingot.framework.security.oauth2.server.authorization.http.converter.CustomOAuth2ErrorParametersConverter;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.authentication.AccountExpiredException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.CredentialsExpiredException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.core.http.converter.OAuth2ErrorHttpMessageConverter;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;

/**
 * <p>将认证失败转换为公开错误响应，统一账号和密码错误提示，隐藏内部异常消息。</p>
 *
 * @author wangchao
 * @since 1.0.0
 */
@Slf4j
public class DefaultAuthenticationFailureHandler implements AuthenticationFailureHandler {
    private static final String INVALID_LOGIN_CREDENTIALS_MESSAGE = "账号或密码不正确，请重新输入";
    private static final String CREDENTIALS_EXPIRED_MESSAGE = "登录凭证已过期，请更新凭证后重试";
    private final OAuth2ErrorHttpMessageConverter errorHttpResponseConverter;

    /** 初始化统一 OAuth2 错误编码器。 */
    public DefaultAuthenticationFailureHandler() {
        this.errorHttpResponseConverter = new OAuth2ErrorHttpMessageConverter();
        this.errorHttpResponseConverter.setErrorConverter(new CustomOAuth2ErrorConverter());
        this.errorHttpResponseConverter.setErrorParametersConverter(new CustomOAuth2ErrorParametersConverter());
    }

    /** 发布认证失败事实；仅框架明确标记的用户过期文案可透传，普通异常继续脱敏。 */
    @Override
    public void onAuthenticationFailure(HttpServletRequest request,
                                        HttpServletResponse response,
                                        AuthenticationException exception) throws IOException, ServletException {
        log.info("[DefaultAuthenticationFailureHandler] 认证失败 type={}", exception.getClass().getSimpleName());

        SecurityContextHolder.clearContext();
        OAuth2Error error;
        if (exception instanceof OAuth2AuthenticationException) {
            error = ((OAuth2AuthenticationException) exception).getError();
            if (OAuth2ErrorCodes.SERVER_ERROR.equals(error.getErrorCode())) {
                error = new OAuth2Error(error.getErrorCode(), BaseErrorCode.INTERNAL_SERVER_ERROR.getText(), error.getUri());
            } else if (StrUtil.isBlank(error.getDescription()) || error.getErrorCode().equals(error.getDescription())) {
                error = new OAuth2Error(error.getErrorCode(), "认证未通过，请检查登录信息后重试", error.getUri());
            }
        } else {
            String message = switch (exception) {
                case AuthenticationServiceException ignored -> BaseErrorCode.INTERNAL_SERVER_ERROR.getText();
                case InvalidLoginCredentialsException ignored -> INVALID_LOGIN_CREDENTIALS_MESSAGE;
                case LockedException ignored -> "账号已锁定，请稍后重试或联系管理员";
                case DisabledException ignored -> "账号已停用，请联系管理员";
                case AccountExpiredException ignored -> "账号已过期，请联系管理员";
                case UserFacingCredentialsExpiredException expired -> StrUtil.isNotBlank(expired.getMessage())
                        ? expired.getMessage() : CREDENTIALS_EXPIRED_MESSAGE;
                case CredentialsExpiredException ignored -> CREDENTIALS_EXPIRED_MESSAGE;
                default -> "认证未通过，请检查登录信息后重试";
            };
            error = new OAuth2Error(BaseErrorCode.BAD_REQUEST.getCode(), message, "");
        }

        // 密码认证失败时发布登录失败事件，供各服务异步处理失败计数和锁定逻辑
        String username = request.getParameter(OAuth2ParameterNames.USERNAME);
        boolean unavailable = SecurityMutationConstants.UNAVAILABLE_CODE.equals(error.getErrorCode());
        if (unavailable) {
            error = new OAuth2Error(SecurityMutationConstants.UNAVAILABLE_CODE,
                    SecurityMutationConstants.UNAVAILABLE_MESSAGE, null);
        }
        if (StrUtil.isNotBlank(username) && !unavailable && !(exception instanceof AuthenticationServiceException)
                && !OAuth2ErrorCodes.SERVER_ERROR.equals(error.getErrorCode())) {
            AuthFailureDTO payload = new AuthFailureDTO();
            payload.setUsername(username);
            payload.setUserType(request.getParameter(InOAuth2ParameterNames.USER_TYPE));
            payload.setTenantId(request.getParameter(InOAuth2ParameterNames.TENANT));
            payload.setIp(WebUtil.getClientIP(request));
            payload.setClientId(request.getParameter(OAuth2ParameterNames.CLIENT_ID));
            payload.setDeviceId(request.getHeader(HeaderConstants.BFF_DEVICE_FINGERPRINT_HEADER));
            payload.setTime(DateUtil.utc());
            payload.setErrorCode(error.getErrorCode());
            payload.setErrorMessage(error.getDescription());
            SpringContextHolder.publishEvent(new LoginFailureEvent(payload));
        }

        ServletServerHttpResponse httpResponse = new ServletServerHttpResponse(response);
        if (unavailable) {
            httpResponse.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
        } else if (OAuth2ErrorCodes.INVALID_CLIENT.equals(error.getErrorCode())) {
            httpResponse.setStatusCode(HttpStatus.UNAUTHORIZED);
        } else {
            httpResponse.setStatusCode(HttpStatus.BAD_REQUEST);
        }
        this.errorHttpResponseConverter.write(error, null, httpResponse);
    }
}
