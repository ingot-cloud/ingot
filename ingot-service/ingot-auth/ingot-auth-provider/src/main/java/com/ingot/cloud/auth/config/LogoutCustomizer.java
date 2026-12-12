package com.ingot.cloud.auth.config;

import com.ingot.framework.commons.utils.CookieUtil;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.LogoutConfigurer;
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler;

/**
 * <p>Description  : LogoutCustomizer.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2022/11/26.</p>
 * <p>Time         : 12:14 PM.</p>
 */
public class LogoutCustomizer implements Customizer<LogoutConfigurer<HttpSecurity>> {

    /** 清除会话并直接返回成功状态，不再跳转到登录页。 */
    @Override
    public void customize(LogoutConfigurer<HttpSecurity> configurer) {
        configurer.deleteCookies(CookieUtil.SESSION_ID_NAME)
                .invalidateHttpSession(true)
                .logoutSuccessHandler(new HttpStatusReturningLogoutSuccessHandler(HttpStatus.OK))
                .permitAll();
    }
}
