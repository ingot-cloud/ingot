package com.ingot.framework.security.oauth2.jwt;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.ingot.framework.commons.constants.HeaderConstants;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.security.core.InSecurityProperties;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import com.ingot.framework.security.oauth2.server.authorization.OnlineTokenService;
import com.ingot.framework.security.oauth2.server.authorization.SessionAuthorityUnavailableException;
import com.ingot.framework.security.oauth2.server.authorization.SessionStoreAvailability;
import com.ingot.framework.security.oauth2.server.authorization.SessionTokenAuthority;
import com.ingot.framework.security.oauth2.server.resource.authentication.JwtInUserConverter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <p>平台身份允许空 {@code org}；租户身份仍比对请求头。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class JwtTenantValidatorTest {
    private static final String SID = "session-1";
    private static final String CLIENT_ID = "ingot";
    private static final long USER_ID = 900001L;
    private static final long TENANT_ID = 11L;

    private final OnlineTokenService onlineTokenService = mock(OnlineTokenService.class);

    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void platformSessionWithoutOrgSucceeds() {
        when(onlineTokenService.getBySid(SID)).thenReturn(Optional.of(platformSession()));
        OAuth2TokenValidatorResult result = validator().validate(jwtWithoutOrg());
        assertFalse(result.hasErrors());
    }

    @Test
    void platformSessionRejectsOrgClaim() {
        when(onlineTokenService.getBySid(SID)).thenReturn(Optional.of(platformSession()));
        OAuth2TokenValidatorResult result = validator().validate(jwtWithOrg(TENANT_ID));
        assertTrue(result.hasErrors());
        assertEquals(OAuth2ErrorCodes.INVALID_TOKEN, result.getErrors().iterator().next().getErrorCode());
    }

    @Test
    void tenantSessionRequiresMatchingTenantHeader() {
        when(onlineTokenService.getBySid(SID)).thenReturn(Optional.of(tenantSession()));
        bindTenantHeader(String.valueOf(TENANT_ID));
        assertFalse(validator().validate(jwtWithOrg(TENANT_ID)).hasErrors());
    }

    @Test
    void tenantSessionRejectsMissingOrg() {
        when(onlineTokenService.getBySid(SID)).thenReturn(Optional.of(tenantSession()));
        bindTenantHeader(String.valueOf(TENANT_ID));
        assertTrue(validator().validate(jwtWithoutOrg()).hasErrors());
    }

    @Test
    void tenantSessionRejectsMismatchedHeader() {
        when(onlineTokenService.getBySid(SID)).thenReturn(Optional.of(tenantSession()));
        bindTenantHeader("99");
        assertTrue(validator().validate(jwtWithOrg(TENANT_ID)).hasErrors());
    }

    @Test
    void missingSessionRejectsEmptyOrg() {
        when(onlineTokenService.getBySid(SID)).thenReturn(Optional.empty());
        assertTrue(validator().validate(jwtWithoutOrg()).hasErrors());
    }

    @Test
    void ignoreRoleStillSkipsTenantCheck() {
        InSecurityProperties properties = new InSecurityProperties();
        properties.setIgnoreTenantValidateRoleCodeList(List.of("role_admin"));
        when(onlineTokenService.getBySid(SID)).thenReturn(Optional.empty());
        Jwt jwt = jwtWithoutOrgBuilder()
                .claim(JwtClaimNamesExtension.SCOPE, List.of("role_admin"))
                .build();
        JwtTenantValidator validator = new JwtTenantValidator(properties, onlineTokenService);
        assertFalse(validator.validate(jwt).hasErrors());
    }

    private interface Authority extends OnlineTokenService, SessionTokenAuthority {}

    @Test
    void validatedAccessIsConsumedOnceAndRevocationIsNotMasked() {
        bindTenantHeader(Long.toString(TENANT_ID));
        var jwt = jwtWithOrg(TENANT_ID);
        var authority = mock(Authority.class);
        var validator = new JwtTenantValidator(new InSecurityProperties(), authority);
        var converter = new JwtInUserConverter(authority, new SessionStoreAvailability(java.time.Duration.ZERO));
        when(authority.resolveAccessToken("token", SID)).thenReturn(Optional.of(tenantSession()))
                .thenReturn(Optional.empty());
        assertFalse(validator.validate(jwt).hasErrors());
        assertEquals(USER_ID, converter.convert(jwt).getId());
        verify(authority).resolveAccessToken("token", SID);
        assertTrue(ValidatedSession.consume(authority, jwt, SID).isEmpty());
        bindTenantHeader(Long.toString(TENANT_ID));
        assertTrue(validator.validate(jwt).hasErrors());
        verify(authority, times(3)).resolveAccessToken("token", SID);
    }

    @Test
    void tokenRequestAuthorityAndExpiryMustAllMatch() {
        var jwt = jwtWithoutOrg();
        var authority = mock(Authority.class);
        var other = mock(Authority.class);
        var validator = new JwtTenantValidator(new InSecurityProperties(), authority);
        var session = platformSession();
        when(authority.resolveAccessToken("token", SID)).thenReturn(Optional.of(session));
        bindTenantHeader("11");
        assertFalse(validator.validate(jwt).hasErrors());
        assertTrue(ValidatedSession.consume(other, jwt, SID).isEmpty());
        assertFalse(validator.validate(jwt).hasErrors());
        assertTrue(ValidatedSession.consume(authority, jwtWithoutOrgBuilder().tokenValue("another").build(), SID).isEmpty());
        assertFalse(validator.validate(jwt).hasErrors());
        bindTenantHeader("11");
        ValidatedSession.consume(authority, jwt, SID);
        assertFalse(validator.validate(jwt).hasErrors());
        session.setExpiresAt(Instant.EPOCH);
        when(authority.resolveAccessToken("token", SID)).thenReturn(Optional.empty());
        assertTrue(ValidatedSession.consume(authority, jwt, SID).isEmpty());
        verify(authority, times(6)).resolveAccessToken("token", SID);
    }

    @Test
    void mismatchAndOutageCannotReusePriorValidation() {
        bindTenantHeader("11");
        var jwt = jwtWithOrg(TENANT_ID);
        var authority = mock(Authority.class);
        var validator = new JwtTenantValidator(new InSecurityProperties(), authority);
        when(authority.resolveAccessToken("token", SID)).thenReturn(Optional.of(tenantSession()))
                .thenThrow(new SessionAuthorityUnavailableException());
        assertFalse(validator.validate(jwt).hasErrors());
        assertThrows(SessionAuthorityUnavailableException.class, () -> validator.validate(jwt));
        assertThrows(SessionAuthorityUnavailableException.class, () -> ValidatedSession.consume(authority, jwt, SID));
        var denied = mock(Authority.class);
        when(denied.resolveAccessToken("token", SID)).thenReturn(Optional.of(tenantSession())).thenReturn(Optional.empty());
        bindTenantHeader("12");
        assertTrue(new JwtTenantValidator(new InSecurityProperties(), denied).validate(jwt).hasErrors());
        assertTrue(ValidatedSession.consume(denied, jwt, SID).isEmpty());
    }

    private JwtTenantValidator validator() {
        return new JwtTenantValidator(new InSecurityProperties(), onlineTokenService);
    }

    private OnlineToken platformSession() {
        return OnlineToken.builder()
                .sid(SID)
                .userId(USER_ID)
                .tenantId(null)
                .clientId(CLIENT_ID)
                .authorizationContext(new AuthorizationContext(
                        AuthorizationDomain.PLATFORM, null, Long.toString(USER_ID), "910001"))
                .authorities(Set.of())
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .build();
    }

    private OnlineToken tenantSession() {
        return OnlineToken.builder()
                .sid(SID)
                .userId(USER_ID)
                .tenantId(TENANT_ID)
                .clientId(CLIENT_ID)
                .authorizationContext(new AuthorizationContext(
                        AuthorizationDomain.TENANT, Long.toString(TENANT_ID), Long.toString(USER_ID), "920001"))
                .authorities(Set.of())
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .build();
    }

    private Jwt jwtWithoutOrg() {
        return jwtWithoutOrgBuilder().build();
    }

    private Jwt.Builder jwtWithoutOrgBuilder() {
        return Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .claim(JwtClaimNamesExtension.SUB, "platform")
                .claim(JwtClaimNamesExtension.AUD, new ArrayList<>(List.of(CLIENT_ID)))
                .claim(JwtClaimNamesExtension.ID, USER_ID)
                .claim(JwtClaimNamesExtension.SID, SID)
                .claim(JwtClaimNamesExtension.SCOPE, List.of("system"));
    }

    private Jwt jwtWithOrg(long tenantId) {
        return jwtWithoutOrgBuilder()
                .claim(JwtClaimNamesExtension.TENANT, tenantId)
                .build();
    }

    private void bindTenantHeader(String tenantId) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(HeaderConstants.TENANT, tenantId);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }
}
