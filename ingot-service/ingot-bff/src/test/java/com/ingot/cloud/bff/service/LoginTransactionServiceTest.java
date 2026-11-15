package com.ingot.cloud.bff.service;

import java.time.Clock;
import com.ingot.cloud.auth.api.rpc.RemoteBffLedgerService;
import com.ingot.cloud.bff.config.BffProperties;
import com.ingot.cloud.bff.error.BffAuthException;
import com.ingot.framework.commons.constants.*;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.support.R;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/**
 * <p>BFF只采用Auth账本的规范结果；SQL并发、撤销和回收由Auth真实MySQL用例验证。</p>
 * @author jy
 * @since 1.0.0
 */
class LoginTransactionServiceTest {
    private final RemoteBffLedgerService remote = mock(RemoteBffLedgerService.class);
    private final LoginTransactionService store = new LoginTransactionService(remote, new BffProperties(), Clock.systemUTC());
    @AfterEach void clearRequest() { RequestContextHolder.resetRequestAttributes(); }

    @Test void preparationUsesServerPreallocatedCookieAndSourceEpoch() {
        var local = transaction(); var canonical = transaction(); canonical.setResultSessionId("server-result-cookie"); canonical.setSourceBindingEpoch(7);
        var result = new BffLedgerResult(); result.setTransaction(canonical); when(remote.execute(any())).thenReturn(R.ok(result));
        store.create(local); assertEquals("server-result-cookie", local.getResultSessionId()); assertEquals(7, local.getSourceBindingEpoch());
    }
    @Test void failedTransitionRestoresOriginalVersionAndStage() {
        var tx = transaction(); tx.setStage(BffLoginStage.AUTHENTICATING); tx.setVersion(2);
        when(remote.execute(any())).thenReturn(R.error(BffErrorCode.TRANSACTION_CONFLICT));
        assertEquals(BffErrorCode.TRANSACTION_CONFLICT, assertThrows(BffAuthException.class, () -> store.transition(tx, BffLoginStage.COMMITTING, null)).getErrorCode());
        assertEquals(2, tx.getVersion()); assertEquals(BffLoginStage.AUTHENTICATING, tx.getStage());
    }
    @Test void commitAdoptsCanonicalIdentityDeadlineAndCookie() {
        var tx = transaction(); var supplied = new BffSession(); supplied.setExpiresAt(9999);
        var canonical = new BffSession(); canonical.setSessionId("same-result-cookie"); canonical.setSid("result-sid"); canonical.setRootId("original-root"); canonical.setGeneration(2); canonical.setExpiresAt(1234);
        var completed = transaction(); completed.setStage(BffLoginStage.COMPLETED);
        var result = new BffLedgerResult(); result.setSession(canonical); result.setTransaction(completed); when(remote.execute(any())).thenReturn(R.ok(result));
        store.commit(tx, supplied, "source-cookie");
        assertEquals(1234, supplied.getExpiresAt()); assertEquals("same-result-cookie", supplied.getSessionId()); assertEquals("original-root", supplied.getRootId()); assertEquals(BffLoginStage.COMPLETED, tx.getStage());
    }
    @Test void commitTimeoutDoesNotAdvanceLocalTransactionOrPretendSuccess() {
        var tx = transaction(); tx.setStage(BffLoginStage.COMMITTING);
        when(remote.execute(any())).thenThrow(new IllegalStateException("connection lost"));
        assertEquals(BffErrorCode.AUTH_UNAVAILABLE, assertThrows(BffAuthException.class, () -> store.commit(tx, new BffSession(), "old")).getErrorCode());
        assertEquals(BffLoginStage.COMMITTING, tx.getStage()); verify(remote, times(1)).execute(any());
    }
    @Test void actualRequestFingerprintAndIpAreSentToAuthority() {
        var request = new MockHttpServletRequest(); request.addHeader(HeaderConstants.BFF_DEVICE_FINGERPRINT_HEADER, "device-proof");
        request.addHeader(HeaderConstants.INNER_CLIENT_REAL_IP, "127.0.0.7"); request.addHeader("User-Agent", "browser");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        when(remote.execute(any())).thenAnswer(call -> {
            BffLedgerCommand command = call.getArgument(0); assertEquals("device-proof", command.getDeviceFingerprint());
            assertEquals("127.0.0.7", command.getClientIp()); assertEquals("browser", command.getUserAgent()); assertEquals(BffLedgerAction.READ_SESSION, command.getAction());
            return R.ok(new BffLedgerResult());
        });
        assertNull(store.readSession(BffConstants.APP_TENANT, "cookie-01234567890123456789"));
    }
    @Test void logoutKeepsCapturedContextAndCookieWithoutReadingNewIdentity() {
        when(remote.execute(any())).thenAnswer(call -> {
            BffLedgerCommand command = call.getArgument(0); assertEquals(BffLedgerAction.LOGOUT, command.getAction());
            assertEquals("captured-version", command.getContextVersion()); assertEquals("captured-cookie", command.getOldSessionId());
            assertEquals("binding", command.getBindingId()); return R.ok(new BffLedgerResult());
        });
        store.logout(BffConstants.APP_TENANT, "binding", "captured-version", "captured-cookie"); verify(remote, times(1)).execute(any());
    }
    @Test void unknownOrDependencyFailureNeverBecomesEmptySession() {
        when(remote.execute(any())).thenReturn(null);
        assertEquals(BffErrorCode.AUTH_UNAVAILABLE, assertThrows(BffAuthException.class, () -> store.readSession(BffConstants.APP_TENANT, "cookie-01234567890123456789")).getErrorCode());
    }
    @Test void recoveryRequiresDedicatedAuthorityCommandAndNeverFallsBackToRead() {
        var tx = transaction(); tx.setResultSessionId("canonical-cookie");
        when(remote.execute(any())).thenAnswer(call -> {
            BffLedgerCommand command = call.getArgument(0);
            assertEquals(BffLedgerAction.RECOVER_SESSION, command.getAction()); assertEquals(tx.getTransactionId(), command.getContextVersion());
            assertEquals(tx.getBindingId(), command.getBindingId()); assertEquals(tx.getResultSessionId(), command.getId());
            return R.error(BffErrorCode.TOKEN_INVALID);
        });
        assertEquals(BffErrorCode.TOKEN_INVALID, assertThrows(BffAuthException.class, () -> store.recoverSession(tx)).getErrorCode());
        verify(remote, times(1)).execute(any());
    }
    @Test void malformedCookieIsRejectedBeforeRpc() { assertNull(store.readSession(BffConstants.APP_TENANT, "legacy")); verifyNoInteractions(remote); }
    private LoginTransaction transaction() { var tx = new LoginTransaction(); tx.setAppId(BffConstants.APP_TENANT); tx.setTransactionId("operation-0123456789012345"); tx.setBindingId("binding"); tx.setStage(BffLoginStage.LOGIN); return tx; }
}
