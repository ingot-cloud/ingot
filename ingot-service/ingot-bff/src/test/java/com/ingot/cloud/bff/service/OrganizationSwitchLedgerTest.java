package com.ingot.cloud.bff.service;

import java.time.Instant;
import java.util.List;
import com.ingot.cloud.auth.api.rpc.RemoteOrganizationSessionService;
import com.ingot.cloud.bff.config.*;
import com.ingot.cloud.bff.error.BffAuthException;
import com.ingot.framework.commons.constants.*;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.commons.utils.BffCookiePolicy;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * <p>验证前台切换遇到后台完成或丢响应时仅恢复当前有效原结果，注销与未知结果不能交付Cookie。</p>
 * @author jy
 * @since 1.0.0
 */
class OrganizationSwitchLedgerTest {
    private static final String BINDING = "binding-01234567890123456789";
    private static final String SOURCE = "source-01234567890123456789";
    private static final String RESULT = "result-01234567890123456789";
    private final LoginTransactionService store = mock(LoginTransactionService.class);
    private final RemoteOrganizationSessionService auth = mock(RemoteOrganizationSessionService.class);
    private final LoginTransaction transaction = new LoginTransaction();
    private OrganizationSwitchService service;
    private MockHttpServletRequest request;
    private BffSession result;

    @BeforeEach
    void prepare() {
        var properties = new BffProperties(); properties.getSecurity().setFingerprintEnabled(false);
        var app = new BffAppRegistration(); app.setAppId(BffConstants.APP_TENANT); app.setDomain(AuthorizationDomain.TENANT);
        app.setOrigin("https://tenant.example.test"); app.setOauthClientId("client"); app.setOauthRedirectUri(app.getOrigin() + "/callback");
        var platform = new BffAppRegistration(); platform.setAppId(BffConstants.APP_PLATFORM); platform.setDomain(AuthorizationDomain.PLATFORM);
        platform.setOrigin("https://platform.example.test"); platform.setOauthClientId("platform-client"); platform.setOauthRedirectUri(platform.getOrigin() + "/callback");
        properties.setApps(List.of(app, platform)); var registry = new BffAppRegistry(properties); registry.validate();
        var sessions = new BffSessionService(properties, registry, store);
        service = new OrganizationSwitchService(registry, properties, sessions, store, auth, mock(OrganizationSwitchAudit.class));
        request = new MockHttpServletRequest("POST", "/bff/auth/tenant/switch-transactions/operation/commit");
        request.addHeader(HttpHeaders.HOST, "tenant.example.test"); request.addHeader(HttpHeaders.ORIGIN, app.getOrigin());
        request.addHeader(HeaderConstants.INNER_BFF_APP_ID, app.getAppId()); request.addHeader(HeaderConstants.BFF_CONTEXT_VERSION, "source-operation");
        request.addHeader(BffConstants.CSRF_HEADER, "csrf"); request.setCookies(new Cookie(BffCookiePolicy.bindingCookieName(true, app.getAppId()), BINDING), new Cookie(BffCookiePolicy.sessionCookieName(true, app.getAppId()), SOURCE));
        var binding = new AuthBinding(); binding.setAppId(app.getAppId()); binding.setBindingId(BINDING); binding.setCsrfToken("csrf");
        when(store.findBinding(app.getAppId(), BINDING)).thenReturn(binding);
        var source = new BffSession(); source.setAppId(app.getAppId()); source.setDomain(app.getDomain().getValue()); source.setClientId("client");
        source.setSessionId(SOURCE); source.setSid("source-sid"); source.setTransactionId("source-operation"); source.setBindingId(BINDING);
        source.setUserId(1L); source.setTenantId("2"); source.setAccessToken("source-access"); source.setExpiresAt(Instant.now().plusSeconds(120).getEpochSecond());
        when(store.readSession(app.getAppId(), SOURCE)).thenReturn(source); when(store.confirm(any())).thenReturn(true);
        transaction.setAppId(app.getAppId()); transaction.setDomain(app.getDomain()); transaction.setTransactionId("operation"); transaction.setBindingId(BINDING);
        transaction.setKind(BffTransactionKind.ORGANIZATION_SWITCH); transaction.setStage(BffLoginStage.LOGIN); transaction.setSourceSessionId(SOURCE);
        transaction.setSourceSid(source.getSid()); transaction.setSourceContextVersion(source.getTransactionId()); transaction.setSourceUserId(1L);
        transaction.setTargetTenantId("3"); transaction.setResultSessionId(RESULT); transaction.setIssuedSid("result-sid"); transaction.setExpiresAt(source.getExpiresAt()); transaction.setAuthenticationExpiresAt(source.getExpiresAt());
        when(store.require(app.getAppId(), "operation", BINDING)).thenReturn(transaction);
        when(store.now()).thenReturn(Instant.now().getEpochSecond()); when(store.deadline(any())).thenReturn(source.getExpiresAt());
        doAnswer(call -> { transaction.setStage(BffLoginStage.AUTHENTICATING); return null; }).when(store).claim(any(), any());
        result = new BffSession(); result.setAppId(app.getAppId()); result.setDomain(app.getDomain().getValue()); result.setClientId("client");
        result.setSessionId(RESULT); result.setSid(transaction.getIssuedSid()); result.setTransactionId("operation"); result.setBindingId(BINDING);
        result.setUserId(1L); result.setTenantId("3"); result.setAccessToken("result-access"); result.setExpiresAt(source.getExpiresAt());
        when(store.readSession(app.getAppId(), RESULT)).thenReturn(result);
        when(store.recoverSession(transaction)).thenReturn(result);
        when(auth.verify(any())).thenReturn(R.ok(Instant.ofEpochSecond(source.getExpiresAt())));
        when(auth.query(any())).thenReturn(R.ok(new OrganizationPage(new OrganizationSummary("3", "B"), true, List.of(), 0, 0, 1, 1)));
    }

    @Test
    void completedWhileIssuanceReplyFailsDeliversOnlyCanonicalResult() {
        doAnswer(call -> { completed(); throw new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE); }).when(auth).issue(anyString(), any());
        var response = new MockHttpServletResponse(); var value = service.commit("operation", request, response);
        assertEquals(BffSwitchStage.COMPLETED, value.stage());
        assertTrue(response.getHeaders(HttpHeaders.SET_COOKIE).stream().anyMatch(header -> header.startsWith(BffCookiePolicy.sessionCookieName(true, BffConstants.APP_TENANT) + "=" + RESULT)));
        verify(auth, times(1)).issue(anyString(), any()); verify(store, never()).commit(any(), any(), any());
        verify(store, never()).transition(any(), any(), any());
    }

    @Test
    void completedButAlreadyLoggedOutNeverDeliversCookie() {
        doAnswer(call -> { completed(); when(store.recoverSession(transaction)).thenReturn(null); throw new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE); }).when(auth).issue(anyString(), any());
        var response = new MockHttpServletResponse(); assertThrows(BffAuthException.class, () -> service.commit("operation", request, response));
        assertTrue(response.getHeaders(HttpHeaders.SET_COOKIE).isEmpty()); verify(auth, times(1)).issue(anyString(), any());
    }

    @Test
    void uncertainUncommittedResultDoesNotBecomeSuccess() {
        doThrow(new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE)).when(auth).issue(anyString(), any());
        var response = new MockHttpServletResponse(); assertThrows(BffAuthException.class, () -> service.commit("operation", request, response));
        assertTrue(response.getHeaders(HttpHeaders.SET_COOKIE).isEmpty()); verify(auth, times(1)).issue(anyString(), any());
    }

    @Test
    void completedResultWithInactiveMembershipStillRecoversAccountContext() {
        completed();
        when(auth.query(any())).thenReturn(R.ok(new OrganizationPage(new OrganizationSummary("3", "B"), false, List.of(), 0, 0, 1, 1)));
        var response = new MockHttpServletResponse();
        assertEquals(BffSwitchStage.COMPLETED, service.resume("operation", request, response).stage());
        assertFalse(response.getHeaders(HttpHeaders.SET_COOKIE).isEmpty());
        verify(store).recoverSession(transaction);
        verify(auth, never()).verify(any()); verify(auth, never()).query(any());
        assertEquals(transaction.getAuthenticationExpiresAt(), result.getExpiresAt());
    }

    @ParameterizedTest
    @EnumSource(value = BffErrorCode.class, names = {"TOKEN_INVALID", "PASSWORD_CHANGE_REQUIRED", "IDENTITY_UNAVAILABLE", "AUTH_UNAVAILABLE"})
    void resultIdentityOrAccountFailureNeverDeliversCookie(BffErrorCode error) {
        completed();
        when(store.recoverSession(transaction)).thenThrow(new BffAuthException(error));
        var response = new MockHttpServletResponse();
        var failure = assertThrows(BffAuthException.class, () -> service.resume("operation", request, response));
        assertEquals(error, failure.getErrorCode());
        assertTrue(response.getHeaders(HttpHeaders.SET_COOKIE).isEmpty());
        verify(store, never()).readSession(BffConstants.APP_TENANT, RESULT);
        verify(auth, never()).verify(any());
    }

    @Test
    void missingOrMismatchedStrictResultCannotFallBackToReadableSession() {
        completed();
        when(store.recoverSession(transaction)).thenReturn(null);
        var response = new MockHttpServletResponse();
        assertThrows(BffAuthException.class, () -> service.resume("operation", request, response));
        result.setBindingId("another-binding"); when(store.recoverSession(transaction)).thenReturn(result);
        assertThrows(BffAuthException.class, () -> service.resume("operation", request, response));
        assertTrue(response.getHeaders(HttpHeaders.SET_COOKIE).isEmpty());
        verify(store, never()).readSession(BffConstants.APP_TENANT, RESULT);
        verify(auth, never()).verify(any());
    }
    private void completed() { transaction.setStage(BffLoginStage.COMPLETED); transaction.setRecoveryExpiresAt(Instant.now().plusSeconds(60).getEpochSecond()); }
}
