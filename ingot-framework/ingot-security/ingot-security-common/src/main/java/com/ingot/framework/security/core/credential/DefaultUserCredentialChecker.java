package com.ingot.framework.security.core.credential;

import com.ingot.framework.security.config.annotation.web.configuration.PasswordEncoderConfiguration;
import com.ingot.framework.security.core.InSecurityMessageSource;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.core.userdetails.InUserMetaKeys;
import com.ingot.framework.security.oauth2.core.InAuthorizationGrantType;
import com.ingot.framework.security.oauth2.core.OAuth2Authentication;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.context.support.MessageSourceAccessor;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.util.Assert;

/**
 * 默认凭证检查器
 * <p>
 * 负责 PASSWORD 授权模式下的密码验证。这是框架内置的基础实现，
 * 服务层可继承本类并在 {@code super.check()} 调用后追加更多策略检查
 * （如密码过期、强制改密等），注册为 Spring Bean 后框架会自动替换本默认实现。
 * </p>
 *
 * <p>密码不匹配时，异常可按失败次数携带内部诊断信息。认证失败处理器统一生成公开提示，
 * 避免泄露账号是否存在或剩余尝试次数。</p>
 *
 * @author jymot
 * @see UserCredentialChecker
 * @since 2026-02-13
 */
@Slf4j
public class DefaultUserCredentialChecker implements UserCredentialChecker {

    /**
     * 未从 meta 拿到 hintAfterAttempts 时的兜底默认：从第 3 次开始给出详细提示
     */
    private static final int DEFAULT_HINT_AFTER_ATTEMPTS = 3;

    protected MessageSourceAccessor messages;

    private PasswordEncoder passwordEncoder;

    public DefaultUserCredentialChecker() {
        setPasswordEncoder(PasswordEncoderConfiguration.createDelegatingPasswordEncoder());
        setMessageSource(new InSecurityMessageSource());
    }

    /**
     * 设置 PasswordEncoder
     */
    @Override
    public void setPasswordEncoder(PasswordEncoder passwordEncoder) {
        Assert.notNull(passwordEncoder, "passwordEncoder cannot be null");
        this.passwordEncoder = passwordEncoder;
    }

    /**
     * 设置 MessageSource
     */
    public void setMessageSource(MessageSource messageSource) {
        this.messages = new MessageSourceAccessor(messageSource);
    }

    /**
     * 仅 PASSWORD 授权模式执行密码验证，其他模式直接通过。
     */
    @Override
    public void check(UserDetails user, OAuth2Authentication token) {
        if (!InAuthorizationGrantType.PASSWORD.equals(token.getGrantType())) {
            return;
        }

        if (token.getCredentials() == null) {
            log.debug("Failed to authenticate since no credentials provided");
            throw new BadCredentialsException(defaultBadCredentialsMessage());
        }

        String presentedPassword = token.getCredentials().toString();
        if (!this.passwordEncoder.matches(presentedPassword, user.getPassword())) {
            log.debug("Failed to authenticate since password does not match stored value");
            throw new InvalidLoginCredentialsException(resolveBadCredentialsMessage(user));
        }
    }

    /**
     * 根据 {@link InUser#getMeta()} 分级返回密码错误消息。
     * <p>
     * 本次失败后的"即将达到的失败次数"为 {@code failedLoginCount + 1}；
     * 若未达到 {@code hintAfterAttempts}，返回通用提示；否则返回"再错 X 次将锁定"。
     * </p>
     */
    protected String resolveBadCredentialsMessage(UserDetails user) {
        if (!(user instanceof InUser inUser)) {
            return defaultBadCredentialsMessage();
        }
        Integer failed = inUser.getMetaValue(InUserMetaKeys.FAILED_LOGIN_COUNT, Integer.class);
        Integer max = inUser.getMetaValue(InUserMetaKeys.MAX_FAILED_ATTEMPTS, Integer.class);
        if (failed == null || max == null || max <= 0) {
            return defaultBadCredentialsMessage();
        }

        Integer hintAfter = inUser.getMetaValue(InUserMetaKeys.HINT_AFTER_ATTEMPTS, Integer.class);
        int hintThreshold = hintAfter != null && hintAfter > 0 ? hintAfter : DEFAULT_HINT_AFTER_ATTEMPTS;

        int attemptsAfterThisFail = failed + 1;
        int remaining = max - attemptsAfterThisFail;
        // 剩余次数 <= 0 意味着"本次失败就会触发自动锁定"；
        // 此时仍由 badCredentials 返回，锁定动作由 RecordLoginFailure 异步落地，
        // 下次登录时会命中 locked 分支给出锁定消息。
        if (remaining <= 0 || attemptsAfterThisFail < hintThreshold) {
            return defaultBadCredentialsMessage();
        }
        return messages.getMessage(
                "AbstractUserDetailsAuthenticationProvider.badCredentialsWithHint",
                new Object[]{remaining},
                "Incorrect password. Your account will be locked after " + remaining + " more failed attempts.");
    }

    private String defaultBadCredentialsMessage() {
        return messages.getMessage(
                "AbstractUserDetailsAuthenticationProvider.badCredentials", "Bad credentials");
    }

    protected PasswordEncoder getPasswordEncoder() {
        return this.passwordEncoder;
    }
}
