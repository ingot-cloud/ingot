package com.ingot.framework.security.authentication;

import java.util.function.Supplier;

import com.ingot.framework.commons.model.security.TokenAuthTypeEnum;
import com.ingot.framework.security.config.annotation.web.configuration.PasswordEncoderConfiguration;
import com.ingot.framework.security.core.InSecurityMessageSource;
import com.ingot.framework.security.core.context.ClientContextHolder;
import com.ingot.framework.security.core.userdetails.InUser;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.AbstractUserDetailsAuthenticationProvider;
import org.springframework.security.authentication.password.CompromisedPasswordChecker;
import org.springframework.security.authentication.password.CompromisedPasswordException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsPasswordService;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.util.Assert;
import org.springframework.util.function.SingletonSupplier;

/**
 * <p>Description  : 自定义AbstractUserDetailsAuthenticationProvider实现.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2022/12/1.</p>
 * <p>Time         : 3:55 PM.</p>
 */
@Slf4j
public class InDaoAuthenticationProvider extends AbstractUserDetailsAuthenticationProvider {

    /**
     * The plaintext password used to perform PasswordEncoder#matches(CharSequence,
     * String)} on when the user is not found to avoid SEC-2056.
     */
    private static final String USER_NOT_FOUND_PASSWORD = "userNotFoundPassword";

    private Supplier<PasswordEncoder> passwordEncoder = SingletonSupplier
            .of(PasswordEncoderConfiguration::createDelegatingPasswordEncoder);

    /**
     * The password used to perform {@link PasswordEncoder#matches(CharSequence, String)}
     * on when the user is not found to avoid SEC-2056. This is necessary, because some
     * {@link PasswordEncoder} implementations will short circuit if the password is not
     * in a valid format.
     */
    private volatile String userNotFoundEncodedPassword;

    private final UserDetailsService userDetailsService;
    private final com.ingot.framework.security.oauth2.server.authorization.CredentialAdmission credentialAdmission;

    private UserDetailsPasswordService userDetailsPasswordService;

    private CompromisedPasswordChecker compromisedPasswordChecker;

    public InDaoAuthenticationProvider(UserDetailsService userDetailsService) {
        this(userDetailsService, null);
    }

    /** Auth提供持久凭据门禁；独立框架接入保留原构造契约。 */
    public InDaoAuthenticationProvider(UserDetailsService userDetailsService,
            com.ingot.framework.security.oauth2.server.authorization.CredentialAdmission credentialAdmission) {
        this.userDetailsService = userDetailsService;
        this.credentialAdmission = credentialAdmission;
    }

    /** 表单登录也在重新读取密码之前捕获代次，不能以旧HttpSession恢复密码证明。 */
    @Override public Authentication authenticate(Authentication authentication) {
        if (credentialAdmission == null) return super.authenticate(authentication);
        var first = userDetailsService.loadUserByUsername(authentication.getName());
        if (!(first instanceof InUser user)) return super.authenticate(authentication);
        var proof = credentialAdmission.capture(user);
        Authentication result = super.authenticate(authentication);
        if (!(result.getPrincipal() instanceof InUser current) || !user.getId().equals(current.getId()) || !user.getUserType().equals(current.getUserType()))
            throw new BadCredentialsException("Credential identity changed");
        credentialAdmission.verified(current, proof);
        return result;
    }

    @Override
    protected void additionalAuthenticationChecks(UserDetails userDetails,
                                                  UsernamePasswordAuthenticationToken authentication) throws AuthenticationException {
        if (authentication.getCredentials() == null) {
            this.logger.debug("Failed to authenticate since no credentials provided");
            throw new BadCredentialsException(this.messages
                    .getMessage("AbstractUserDetailsAuthenticationProvider.badCredentials", "Bad credentials"));
        }
        String presentedPassword = authentication.getCredentials().toString();
        if (!this.passwordEncoder.get().matches(presentedPassword, userDetails.getPassword())) {
            this.logger.debug("Failed to authenticate since password does not match stored value");
            throw new BadCredentialsException(this.messages
                    .getMessage("AbstractUserDetailsAuthenticationProvider.badCredentials", "Bad credentials"));
        }
    }

    @Override
    protected void doAfterPropertiesSet() {
        Assert.notNull(this.userDetailsService, "A UserDetailsService must be set");
        // 强制使用 IngotSecurityMessageSource，覆盖默认的以及MessageSourceAware接口注入的MessageSource
        setMessageSource(new InSecurityMessageSource());
    }

    @Override
    protected final UserDetails retrieveUser(String username, UsernamePasswordAuthenticationToken authentication)
            throws AuthenticationException {
        prepareTimingAttackProtection();
        try {
            UserDetails loadedUser = this.getUserDetailsService().loadUserByUsername(username);
            if (loadedUser == null) {
                throw new InternalAuthenticationServiceException(
                        "UserDetailsService returned null, which is an interface contract violation");
            }
            // 填充客户端信息，使用默认TokenAuthType
            if (loadedUser instanceof InUser inUser) {
                loadedUser = inUser.toBuilder()
                        .clientId(ClientContextHolder.get())
                        .tokenAuthType(TokenAuthTypeEnum.STANDARD.getValue())
                        .build();
            }
            return loadedUser;
        } catch (UsernameNotFoundException ex) {
            mitigateAgainstTimingAttack(authentication);
            throw ex;
        } catch (InternalAuthenticationServiceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new InternalAuthenticationServiceException(ex.getMessage(), ex);
        }
    }

    @Override
    protected Authentication createSuccessAuthentication(Object principal, Authentication authentication,
                                                         UserDetails user) {
        String presentedPassword = authentication.getCredentials().toString();
        boolean isPasswordCompromised = this.compromisedPasswordChecker != null
                && this.compromisedPasswordChecker.check(presentedPassword).isCompromised();
        if (isPasswordCompromised) {
            throw new CompromisedPasswordException("The provided password is compromised, please change your password");
        }
        boolean upgradeEncoding = this.userDetailsPasswordService != null
                && this.passwordEncoder.get().upgradeEncoding(user.getPassword());
        if (upgradeEncoding) {
            String newPassword = this.passwordEncoder.get().encode(presentedPassword);
            user = this.userDetailsPasswordService.updatePassword(user, newPassword);
        }
        return super.createSuccessAuthentication(principal, authentication, user);
    }

    private void prepareTimingAttackProtection() {
        if (this.userNotFoundEncodedPassword == null) {
            this.userNotFoundEncodedPassword = this.passwordEncoder.get().encode(USER_NOT_FOUND_PASSWORD);
        }
    }

    private void mitigateAgainstTimingAttack(UsernamePasswordAuthenticationToken authentication) {
        if (authentication.getCredentials() != null) {
            String presentedPassword = authentication.getCredentials().toString();
            this.passwordEncoder.get().matches(presentedPassword, this.userNotFoundEncodedPassword);
        }
    }

    /**
     * Sets the PasswordEncoder instance to be used to encode and validate passwords. If
     * not set, the password will be compared using
     * {@link PasswordEncoderConfiguration#createDelegatingPasswordEncoder()}
     *
     * @param passwordEncoder must be an instance of one of the {@code PasswordEncoder}
     *                        types.
     */
    public void setPasswordEncoder(PasswordEncoder passwordEncoder) {
        Assert.notNull(passwordEncoder, "passwordEncoder cannot be null");
        this.passwordEncoder = () -> passwordEncoder;
        this.userNotFoundEncodedPassword = null;
    }

    protected PasswordEncoder getPasswordEncoder() {
        return this.passwordEncoder.get();
    }

    protected UserDetailsService getUserDetailsService() {
        return this.userDetailsService;
    }

    public void setUserDetailsPasswordService(UserDetailsPasswordService userDetailsPasswordService) {
        this.userDetailsPasswordService = userDetailsPasswordService;
    }

    /**
     * Sets the {@link CompromisedPasswordChecker} to be used before creating a successful
     * authentication. Defaults to {@code null}.
     *
     * @param compromisedPasswordChecker the {@link CompromisedPasswordChecker} to use
     * @since 6.3
     */
    public void setCompromisedPasswordChecker(CompromisedPasswordChecker compromisedPasswordChecker) {
        this.compromisedPasswordChecker = compromisedPasswordChecker;
    }
}
