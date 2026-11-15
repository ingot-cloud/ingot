package com.ingot.cloud.bff.service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import com.ingot.cloud.auth.api.rpc.RemoteAuthTokenService;
import com.ingot.cloud.bff.config.*;
import com.ingot.cloud.bff.error.*;
import com.ingot.cloud.bff.model.dto.*;
import com.ingot.framework.commons.constants.*;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.commons.utils.BffCookiePolicy;
import com.ingot.framework.security.account.domain.port.outbound.AccountLockSignalPort;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.*;
import org.springframework.mock.web.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/**
 * <p>真实BFF编排与Cookie/来源边界；Auth账本端口为可控夹具，不冒充真实数据库或账号验收。</p>
 * @author jy
 * @since 1.0.0
 */
class SameOriginLoginLedgerTest {
    private static final String BINDING = "binding-01234567890123456789";
    private static final String RESULT = "result-cookie-012345678901234";
    private static final long USER = 9007199254740993L;
    private final LoginTransactionService store = mock(LoginTransactionService.class);
    private final RemoteAuthTokenService auth = mock(RemoteAuthTokenService.class);
    private final AtomicReference<LoginTransaction> transaction = new AtomicReference<>();
    private BffAuthService service;
    private BffSessionService sessions;
    private BffProperties properties;

    @BeforeEach void prepare() {
        properties = new BffProperties(); properties.getSecurity().setFingerprintEnabled(false);
        properties.setApps(List.of(app("platform"), app("tenant")));
        var registry = new BffAppRegistry(properties); registry.validate();
        sessions = new BffSessionService(properties, registry, store);
        service = new BffAuthService(properties, registry, sessions, store, auth, mock(AccountLockSignalPort.class), new AccountLockBffProperties(), mock(BffMetrics.class));
        when(store.deadline(any())).thenAnswer(call -> { LoginTransaction tx = call.getArgument(0); return tx.getAuthenticationExpiresAt() > 0 ? Math.min(tx.getExpiresAt(), tx.getAuthenticationExpiresAt()) : tx.getExpiresAt(); });
        when(store.now()).thenAnswer(call -> Instant.now().getEpochSecond()); when(store.bindingTtl(anyString(), anyString())).thenReturn(600L);
        when(store.findBinding(anyString(), eq(BINDING))).thenAnswer(call -> { var binding = new AuthBinding(); binding.setAppId(call.getArgument(0)); binding.setBindingId(BINDING); binding.setCsrfToken("csrf"); return binding; });
        doAnswer(call -> { LoginTransaction tx = call.getArgument(0); tx.setResultSessionId(RESULT); transaction.set(tx); return null; }).when(store).create(any());
        when(store.require(anyString(), anyString(), eq(BINDING))).thenAnswer(call -> transaction.get());
        doAnswer(call -> { LoginTransaction tx = call.getArgument(0); BffLoginStage expected = call.getArgument(1); if (tx.getStage() != expected) throw new BffAuthException(BffErrorCode.TRANSACTION_BUSY); tx.setStage(BffLoginStage.AUTHENTICATING); tx.setLeaseUntil(Instant.now().plusSeconds(30).getEpochSecond()); return null; }).when(store).claim(any(), any());
        doAnswer(call -> { LoginTransaction tx = call.getArgument(0); tx.setStage(call.getArgument(1)); return null; }).when(store).transition(any(), any(), any());
        when(store.inspectCandidate(any())).thenAnswer(call -> { BffSession value = call.getArgument(0); value.setUserId(USER); value.setExpiresAt(Math.min(value.getExpiresAt(), Instant.now().plusSeconds(120).getEpochSecond())); return value; });
        doAnswer(call -> { LoginTransaction tx = call.getArgument(0); BffSession value = call.getArgument(1); tx.setStage(BffLoginStage.COMPLETED); tx.setResultSessionId(value.getSessionId()); return null; }).when(store).commit(any(), any(), any());
        when(auth.preAuthorize(any(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyMap())).thenAnswer(call -> pre(List.of(Map.of("id", "42", "name", "A")), true));
        when(auth.authorize(any(), anyString(), any(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(R.ok(Map.of("code", "code")));
        when(auth.token(anyMap())).thenReturn(R.ok(Map.of(InOAuth2ParameterNames.ACCESS_TOKEN, jwt(), InOAuth2ParameterNames.REFRESH_TOKEN, "server-refresh")));
    }
    @ParameterizedTest @ValueSource(strings = {"platform", "tenant"})
    void noCookieBeforeDurableCommitAndCanonicalCutoffIsUsed(String entry) {
        prepareTransaction(entry); var response = new MockHttpServletResponse();
        doAnswer(call -> { BffSession pending = call.getArgument(1); assertFalse(response.getHeaders(HttpHeaders.SET_COOKIE).stream().anyMatch(value -> value.startsWith(BffCookiePolicy.sessionCookieName(true, entry + "-admin"))));
            assertNull(pending.getAccessToken()); assertEquals(RESULT, pending.getSessionId()); return null; }).when(store).registerIssuance(any(), any());
        assertEquals(BffLoginStage.COMPLETED, ((BffTransactionView) service.login(entry, login(), request(entry), response).getData()).stage());
        var header = response.getHeaders(HttpHeaders.SET_COOKIE).stream().filter(value -> value.startsWith(BffCookiePolicy.sessionCookieName(true, entry + "-admin"))).findFirst().orElseThrow();
        assertTrue(header.contains(RESULT)); assertFalse(header.contains("Max-Age="));
        var order = inOrder(store, auth); order.verify(store).registerIssuance(any(), any()); order.verify(auth).token(anyMap()); order.verify(store).commit(any(), any(), any());
    }
    @Test void multiOrganizationSelectionWaitsWithoutIssuingAndRejectsUnlistedTenant() {
        prepareTransaction("tenant"); doReturn(pre(List.of(Map.of("id", "42", "name", "A"), Map.of("id", "43", "name", "B")), true)).when(auth).preAuthorize(any(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyMap());
        assertEquals(BffLoginStage.SELECT_TENANT, ((BffTransactionView) service.login("tenant", login(), request("tenant"), new MockHttpServletResponse()).getData()).stage());
        verify(auth, never()).token(anyMap()); assertThrows(BffAuthException.class, () -> service.selectTenant("44", transaction.get().getTransactionId(), request("tenant"), new MockHttpServletResponse()));
        assertEquals(BffLoginStage.COMPLETED, ((BffTransactionView) service.selectTenant("43", transaction.get().getTransactionId(), request("tenant"), new MockHttpServletResponse()).getData()).stage());
        verify(auth, times(1)).token(anyMap());
    }
    @Test void missingAuthenticationDeadlineIsUnavailableAndDoesNotIssue() {
        prepareTransaction("tenant"); doReturn(pre(List.of(Map.of("id", "42", "name", "A")), false)).when(auth).preAuthorize(any(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyMap());
        assertError(BffErrorCode.AUTH_UNAVAILABLE, () -> service.login("tenant", login(), request("tenant"), new MockHttpServletResponse())); verify(auth, never()).token(anyMap());
    }
    @Test void authOutageIsUnknownAndDoesNotReplayPasswordRequest() {
        prepareTransaction("tenant"); doThrow(new IllegalStateException("unavailable")).when(auth).preAuthorize(any(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyMap());
        assertError(BffErrorCode.AUTH_UNAVAILABLE, () -> service.login("tenant", login(), request("tenant"), new MockHttpServletResponse())); assertEquals(BffLoginStage.UNKNOWN, transaction.get().getStage());
        assertError(BffErrorCode.TRANSACTION_BUSY, () -> service.login("tenant", login(), request("tenant"), new MockHttpServletResponse()));
        verify(auth, times(1)).preAuthorize(any(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyMap());
    }
    @Test void uncertainCommitDoesNotSetCookieOrRevokeBySid() {
        prepareTransaction("tenant"); doThrow(new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE)).when(store).commit(any(), any(), any()); var response = new MockHttpServletResponse();
        assertError(BffErrorCode.AUTH_UNAVAILABLE, () -> service.login("tenant", login(), request("tenant"), response));
        assertTrue(response.getHeaders(HttpHeaders.SET_COOKIE).isEmpty()); verify(auth, times(1)).token(anyMap()); verify(store, never()).enqueueRevoke(any()); assertEquals(BffLoginStage.UNKNOWN, transaction.get().getStage());
    }
    @Test void candidateIdentityFailureCannotDeliverCookie() {
        prepareTransaction("tenant"); doThrow(new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE)).when(store).inspectCandidate(any()); var response = new MockHttpServletResponse();
        assertError(BffErrorCode.AUTH_UNAVAILABLE, () -> service.login("tenant", login(), request("tenant"), response));
        verify(store, never()).commit(any(), any(), any()); assertTrue(response.getHeaders(HttpHeaders.SET_COOKIE).isEmpty());
        verify(store, never()).enqueueRevoke(any()); verify(auth, times(1)).token(anyMap()); assertEquals(BffLoginStage.UNKNOWN, transaction.get().getStage());
    }
    @Test void resumeRequiresStrictAuthorityBeforeCookieDeliveryAndKeepsOriginalDeadline() {
        prepareTransaction("tenant"); service.login("tenant", login(), request("tenant"), new MockHttpServletResponse());
        var tx = transaction.get(); var canonical = new BffSession(); canonical.setAppId("tenant-admin"); canonical.setSessionId(RESULT);
        canonical.setBindingId(BINDING); canonical.setSid("canonical-sid"); canonical.setUserId(USER); canonical.setExpiresAt(Instant.now().plusSeconds(90).getEpochSecond());
        when(store.recoverSession(tx)).thenReturn(canonical); when(store.readSession("tenant-admin", RESULT)).thenReturn(canonical);
        var response = new MockHttpServletResponse(); service.resume("tenant", tx.getTransactionId(), request("tenant"), response);
        assertEquals(1, response.getHeaders(HttpHeaders.SET_COOKIE).size()); assertTrue(response.getHeader(HttpHeaders.SET_COOKIE).contains(RESULT));
        var order = inOrder(store); order.verify(store).recoverSession(tx); order.verify(store).readSession("tenant-admin", RESULT);
        when(store.recoverSession(tx)).thenThrow(new BffAuthException(BffErrorCode.TOKEN_INVALID));
        var denied = new MockHttpServletResponse(); assertError(BffErrorCode.TOKEN_INVALID, () -> service.resume("tenant", tx.getTransactionId(), request("tenant"), denied));
        assertTrue(denied.getHeaders(HttpHeaders.SET_COOKIE).isEmpty());
        doThrow(new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE)).when(store).recoverSession(tx);
        var unavailable = new MockHttpServletResponse(); assertError(BffErrorCode.AUTH_UNAVAILABLE, () -> service.resume("tenant", tx.getTransactionId(), request("tenant"), unavailable));
        assertTrue(unavailable.getHeaders(HttpHeaders.SET_COOKIE).isEmpty());
    }
    @Test void durableLogoutSuccessNeverDeletesOrReplacesCookies() {
        var request = request("tenant"); request.addHeader(HeaderConstants.BFF_CONTEXT_VERSION, "captured-context"); var response = new MockHttpServletResponse();
        assertTrue(service.logout(request, response).isSuccess()); assertTrue(response.getHeaders(HttpHeaders.SET_COOKIE).isEmpty());
        verify(store).logout("tenant-admin", BINDING, "captured-context", null);
    }
    @Test void logoutFailureIs503AndNeverLooksLikeSuccessOrClearsCookies() {
        doThrow(new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE)).when(store).logout(anyString(), anyString(), any(), any()); var response = new MockHttpServletResponse();
        assertError(BffErrorCode.AUTH_UNAVAILABLE, () -> service.logout(request("tenant"), response)); assertTrue(response.getHeaders(HttpHeaders.SET_COOKIE).isEmpty());
    }
    @Test void logoutRequiresOriginalCsrfAndOrigin() {
        var missing = request("tenant"); missing.removeHeader(BffConstants.CSRF_HEADER);
        assertError(BffErrorCode.CSRF_INVALID, () -> service.logout(missing, new MockHttpServletResponse()));
        var foreign = request("tenant"); foreign.removeHeader(HttpHeaders.ORIGIN); foreign.addHeader(HttpHeaders.ORIGIN, "https://evil.example");
        assertError(BffErrorCode.ENTRY_MISMATCH, () -> service.logout(foreign, new MockHttpServletResponse())); verify(store, never()).logout(anyString(), anyString(), any(), any());
    }
    @Test void fingerprintCannotFallbackToIpWhenDeviceIsRequired() {
        properties.getSecurity().setFingerprintEnabled(true); properties.getSecurity().setFingerprintMode(BffFingerprintMode.DEVICE);
        assertError(BffErrorCode.INVALID_REQUEST, () -> sessions.fingerprint(request("tenant")));
        var request = request("tenant"); request.addHeader(HeaderConstants.BFF_DEVICE_FINGERPRINT_HEADER, "device"); assertEquals("device", sessions.fingerprint(request));
    }
    @Test void unknownLoginFieldsAreRejected() { assertThrows(BffAuthException.class, () -> login().rejectUnknown("redirect_uri", "https://evil.example")); }
    private void prepareTransaction(String entry) { service.createTransaction(entry, request(entry), new MockHttpServletResponse()); }
    private BffLoginDTO login() { var body = new BffLoginDTO(); body.setUsername("alice"); body.setPassword("memory-only"); body.setTransactionId(transaction.get() == null ? "unprepared" : transaction.get().getTransactionId()); return body; }
    private MockHttpServletRequest request(String entry) { var app = app(entry); var request = new MockHttpServletRequest("POST", "/bff/auth/" + entry + "/login"); request.addHeader(HttpHeaders.HOST, app.getOrigin().substring(8)); request.addHeader(HttpHeaders.ORIGIN, app.getOrigin()); request.addHeader(HeaderConstants.INNER_BFF_APP_ID, app.getAppId()); request.addHeader(BffConstants.CSRF_HEADER, "csrf"); request.setCookies(new Cookie(BffCookiePolicy.bindingCookieName(true, app.getAppId()), BINDING)); return request; }
    private BffAppRegistration app(String entry) { var value = new BffAppRegistration(); value.setAppId(entry + "-admin"); value.setDomain("tenant".equals(entry) ? AuthorizationDomain.TENANT : AuthorizationDomain.PLATFORM); value.setOrigin("https://127.0.0.1:" + ("tenant".equals(entry) ? 9443 : 8443)); value.setOauthClientId("in-bff-" + entry); value.setOauthRedirectUri(value.getOrigin() + "/internal-callback"); return value; }
    private ResponseEntity<R<Map<String, Object>>> pre(List<Map<String, String>> tenants, boolean deadline) { var data = new HashMap<String, Object>(); data.put("allows", tenants); if (deadline) data.put(BffConstants.AUTHENTICATION_EXPIRES_AT, Instant.now().plusSeconds(300).toString()); return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, "JSESSIONID=preauth-cookie; Path=/; HttpOnly").body(R.ok(data)); }
    private String jwt() { return "e30." + Base64.getUrlEncoder().withoutPadding().encodeToString("{\"sid\":\"server-issued-sid\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ".signature"; }
    private void assertError(BffErrorCode expected, org.junit.jupiter.api.function.Executable executable) { assertEquals(expected, assertThrows(BffAuthException.class, executable).getErrorCode()); }
}
