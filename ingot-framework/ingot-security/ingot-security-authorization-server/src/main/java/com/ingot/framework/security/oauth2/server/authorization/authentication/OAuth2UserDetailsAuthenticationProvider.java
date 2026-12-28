package com.ingot.framework.security.oauth2.server.authorization.authentication;

import com.ingot.framework.security.oauth2.server.authorization.CredentialAdmission;
import com.ingot.framework.commons.model.security.TokenAuthTypeEnum;
import com.ingot.framework.security.config.annotation.web.configuration.PasswordEncoderConfiguration;
import com.ingot.framework.security.core.InSecurityMessageSource;
import com.ingot.framework.security.core.credential.DefaultUserCredentialChecker;
import com.ingot.framework.security.core.credential.InvalidLoginCredentialsException;
import com.ingot.framework.security.core.credential.UserCredentialChecker;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.core.userdetails.InUserDetailsChecker;
import com.ingot.framework.security.core.userdetails.OAuth2UserDetailsServiceManager;
import com.ingot.framework.security.oauth2.core.InAuthorizationGrantType;
import com.ingot.framework.security.oauth2.core.OAuth2ErrorUtils;
import com.ingot.framework.security.oauth2.server.authorization.client.DefaultRegisteredClientChecker;
import com.ingot.framework.security.oauth2.server.authorization.client.RegisteredClientChecker;
import com.ingot.framework.security.oauth2.server.authorization.client.RegisteredClientOps;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.AbstractUserDetailsAuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.mapping.GrantedAuthoritiesMapper;
import org.springframework.security.core.authority.mapping.NullAuthoritiesMapper;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsChecker;
import org.springframework.security.core.userdetails.UserDetailsPasswordService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.util.Assert;

import static com.ingot.framework.security.oauth2.server.authorization.authentication.OAuth2AuthenticationProviderUtils.getAuthenticatedClientElseThrowInvalidClient;

/**
 * <p>按直接 grant 或预授权凭证请求校验客户端准入，再检查账号状态与凭证。</p>
 *
 * @author wangchao
 * @since 1.0.0
 */
@Slf4j
public class OAuth2UserDetailsAuthenticationProvider extends AbstractUserDetailsAuthenticationProvider {

    /**
     * The plaintext password used to perform PasswordEncoder#matches(CharSequence,
     * String)} on when the user is not found to avoid SEC-2056.
     */
    private static final String USER_NOT_FOUND_PASSWORD = "userNotFoundPassword";

    /**
     * The password used to perform {@link PasswordEncoder#matches(CharSequence, String)}
     * on when the user is not found to avoid SEC-2056. This is necessary, because some
     * {@link PasswordEncoder} implementations will short circuit if the password is not
     * in a valid format.
     */
    private volatile String userNotFoundEncodedPassword;

    private OAuth2UserDetailsServiceManager userDetailsServiceManager;
    private UserDetailsPasswordService userDetailsPasswordService;
    private PasswordEncoder passwordEncoder;
    private UserDetailsChecker authenticationChecks = new InUserDetailsChecker();
    private RegisteredClientChecker clientChecker = new DefaultRegisteredClientChecker();
    private GrantedAuthoritiesMapper authoritiesMapper = new NullAuthoritiesMapper();
    private UserCredentialChecker credentialChecker = new DefaultUserCredentialChecker();
    private final CredentialAdmission credentialAdmission;

    public OAuth2UserDetailsAuthenticationProvider() {
        this(null);
    }

    /** Auth启用持久账本时提供凭据门禁，独立框架使用者保留原无参构造契约。 */
    public OAuth2UserDetailsAuthenticationProvider(CredentialAdmission credentialAdmission) {
        this.credentialAdmission = credentialAdmission;
        setPasswordEncoder(PasswordEncoderConfiguration.createDelegatingPasswordEncoder());
    }

    /** 预授权标记仅改变客户端 grant 准入，保留原凭证方式和全部账号、密码校验。 */
    @Override
    public Authentication authenticate(Authentication authentication) throws AuthenticationException {
        OAuth2UserDetailsAuthenticationToken unauthenticatedToken =
                (OAuth2UserDetailsAuthenticationToken) authentication;

        // 验证 client
        OAuth2ClientAuthenticationToken clientPrincipal =
                getAuthenticatedClientElseThrowInvalidClient(unauthenticatedToken);
        RegisteredClient registeredClient = clientPrincipal.getRegisteredClient();

        var requiredGrant = unauthenticatedToken instanceof OAuth2PreAuthorizationUserDetailsAuthenticationToken
                ? InAuthorizationGrantType.PRE_AUTHORIZATION_CODE : unauthenticatedToken.getGrantType();
        if (registeredClient == null ||
                !registeredClient.getAuthorizationGrantTypes().contains(requiredGrant)) {
            OAuth2ErrorUtils.throwAuthenticationException(OAuth2ErrorCodes.UNAUTHORIZED_CLIENT);
        }

        this.clientChecker.check(registeredClient);
        UserDetails user = retrieveUser(registeredClient, unauthenticatedToken);
        java.util.Map<String, Long> proof = null;
        if (credentialAdmission != null && user instanceof InUser first) {
            proof = credentialAdmission.capture(first);
            user = retrieveUser(registeredClient, unauthenticatedToken);
            if (!(user instanceof InUser fresh) || !first.getId().equals(fresh.getId())
                    || !first.getUserType().equals(fresh.getUserType())) throw new BadCredentialsException("Credential identity changed");
        }
        this.authenticationChecks.check(user);
        this.credentialChecker.check(user, unauthenticatedToken);
        if (credentialAdmission != null && user instanceof InUser current) {
            if (InAuthorizationGrantType.PASSWORD.equals(unauthenticatedToken.getGrantType()))
                credentialAdmission.verifiedPassword(current, proof);
            else credentialAdmission.verified(current, proof);
        }
        return createSuccessAuthentication(user, unauthenticatedToken);
    }

    @Override
    public boolean supports(Class<?> authentication) {
        return (OAuth2UserDetailsAuthenticationToken.class.isAssignableFrom(authentication));
    }

    @Override
    protected void doAfterPropertiesSet() {
        Assert.notNull(this.userDetailsServiceManager, "A OAuth2UserDetailsService must be set");
        // 强制使用 InSecurityMessageSource，覆盖默认的以及MessageSourceAware接口注入的MessageSource
        InSecurityMessageSource messageSource = new InSecurityMessageSource();
        setMessageSource(messageSource);
        // 同步 MessageSource 给定制化 checker，以便使用统一 i18n 资源
        if (this.authenticationChecks instanceof InUserDetailsChecker checker) {
            checker.setMessageSource(messageSource);
        }
        // 使用相同 PasswordEncoder
        this.credentialChecker.setPasswordEncoder(this.passwordEncoder);
    }

    protected UserDetails retrieveUser(RegisteredClient registeredClient,
                                       OAuth2UserDetailsAuthenticationToken authentication) {
        prepareTimingAttackProtection();
        try {
            UserDetails loadedUser = this.getUserDetailsServiceManager().loadUser(authentication);
            // 填充客户端信息
            TokenAuthTypeEnum tokenAuthType = RegisteredClientOps.of(registeredClient).getTokenAuthType();
            if (loadedUser instanceof InUser inUser) {
                loadedUser = inUser.toBuilder()
                        .clientId(registeredClient.getClientId())
                        .tokenAuthType(tokenAuthType.getValue())
                        .build();
            }
            return loadedUser;
        } catch (UsernameNotFoundException ex) {
            mitigateAgainstTimingAttack(authentication);
            log.debug("Failed to find user '" + authentication.getName() + "'");
            if (!this.hideUserNotFoundExceptions) {
                throw ex;
            }
            String message = this.messages.getMessage(
                    "AbstractUserDetailsAuthenticationProvider.badCredentials", "Bad credentials");
            if (InAuthorizationGrantType.PASSWORD.equals(authentication.getGrantType())) {
                throw new InvalidLoginCredentialsException(message);
            }
            throw new BadCredentialsException(message);
        }
    }

    protected Authentication createSuccessAuthentication(UserDetails user,
                                                         OAuth2UserDetailsAuthenticationToken authentication) {
        boolean upgradeEncoding = this.userDetailsPasswordService != null
                && this.passwordEncoder.upgradeEncoding(user.getPassword());
        log.debug("[OAuth2UserDetailsAuthenticationProvider] - 是否进行upgradeEncoding={}", upgradeEncoding);
        if (upgradeEncoding) {
            String presentedPassword = authentication.getCredentials().toString();
            String newPassword = this.passwordEncoder.encode(presentedPassword);
            user = this.userDetailsPasswordService.updatePassword(user, newPassword);
        }

        OAuth2UserDetailsAuthenticationToken result =
                OAuth2UserDetailsAuthenticationToken.authenticated(user,
                        user.getPassword(),
                        authentication.getClient(),
                        this.authoritiesMapper.mapAuthorities(user.getAuthorities()));
        result.setDetails(authentication.getDetails());
        return result;
    }

    @Override
    protected final void additionalAuthenticationChecks(UserDetails userDetails,
                                                        UsernamePasswordAuthenticationToken authentication) throws AuthenticationException {
        throw new RuntimeException("不可调用该方法(additionalAuthenticationChecks)");
    }

    @Override
    protected final UserDetails retrieveUser(String username, UsernamePasswordAuthenticationToken authentication)
            throws AuthenticationException {
        throw new RuntimeException("不可调用该方法(retrieveUser)");
    }

    @Override
    protected final Authentication createSuccessAuthentication(Object principal, Authentication authentication, UserDetails user) {
        throw new RuntimeException("不可调用该方法(createSuccessAuthentication)");
    }

    private void prepareTimingAttackProtection() {
        if (this.userNotFoundEncodedPassword == null) {
            this.userNotFoundEncodedPassword = this.passwordEncoder.encode(USER_NOT_FOUND_PASSWORD);
        }
    }

    private void mitigateAgainstTimingAttack(OAuth2UserDetailsAuthenticationToken authentication) {
        if (authentication.getCredentials() != null) {
            String presentedPassword = authentication.getCredentials().toString();
            this.passwordEncoder.matches(presentedPassword, this.userNotFoundEncodedPassword);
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
        this.passwordEncoder = passwordEncoder;
        this.userNotFoundEncodedPassword = null;
    }

    protected PasswordEncoder getPasswordEncoder() {
        return this.passwordEncoder;
    }

    public void setUserDetailsServiceManager(OAuth2UserDetailsServiceManager userDetailsServiceManager) {
        this.userDetailsServiceManager = userDetailsServiceManager;
    }

    protected OAuth2UserDetailsServiceManager getUserDetailsServiceManager() {
        return this.userDetailsServiceManager;
    }

    public void setUserDetailsPasswordService(UserDetailsPasswordService userDetailsPasswordService) {
        this.userDetailsPasswordService = userDetailsPasswordService;
    }

    public void setAuthenticationChecks(UserDetailsChecker authenticationChecks) {
        this.authenticationChecks = authenticationChecks;
    }

    public void setClientChecker(RegisteredClientChecker clientChecker) {
        this.clientChecker = clientChecker;
    }

    protected UserDetailsChecker getAuthenticationChecks() {
        return authenticationChecks;
    }

    public void setAuthoritiesMapper(GrantedAuthoritiesMapper authoritiesMapper) {
        this.authoritiesMapper = authoritiesMapper;
    }

    /**
     * 设置凭证检查器。
     * 注册了自定义 {@link UserCredentialChecker}
     */
    public void setCredentialChecker(UserCredentialChecker credentialChecker) {
        Assert.notNull(credentialChecker, "credentialChecker cannot be null");
        this.credentialChecker = credentialChecker;
    }

    protected UserCredentialChecker getCredentialChecker() {
        return this.credentialChecker;
    }
}
