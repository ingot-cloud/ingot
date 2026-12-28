package com.ingot.cloud.auth.ledger;

import java.util.*;
import java.util.concurrent.*;
import com.ingot.framework.security.core.userdetails.InUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.security.authentication.*;
import org.springframework.security.core.context.*;
import org.springframework.web.context.request.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>真实MySQL验证预授权消费、撤销、旧Cookie及密码证明的持久栅栏。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerPreAuthorizationIntegrationTest extends LedgerMysqlFixture {
    private static final String SESSION = "preauth-session-0123456789012345";
    private final InUser user = InUser.stateless(1L, null, "client", "0", "0", "alice", List.of(), List.of(), Map.of());

    @AfterEach void clearRequest() { RequestContextHolder.resetRequestAttributes(); }

    @Test void oldHttpSessionOrClientParameterDoesNotCreateProof() {
        var request = request(); request.addParameter("session_id", SESSION);
        request.getSession().setAttribute("SPRING_SECURITY_CONTEXT", context());
        var sessions = new LedgerPreAuthorizationSessions(ledger);
        assertTrue(sessions.loadDeferredContext(request).isGenerated());
        assertThrows(BadCredentialsException.class, () -> sessions.saveContext(context(), request, new MockHttpServletResponse()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_token", Integer.class));
    }
    @Test void restartKeepsOriginalContextAndSingleUseConsumption() {
        var request = request(); var sessions = fresh(request);
        var restarted = new LedgerPreAuthorizationSessions(store(INCARNATION, true));
        assertEquals("alice", restarted.loadDeferredContext(request).get().getAuthentication().getName());
        String id = grant();
        ledger.transaction(tx -> { LedgerPreAuthorizationSessions.consume(tx, id, "authorization-one"); return null; });
        assertThrows(BadCredentialsException.class, () -> ledger.transaction(tx -> { LedgerPreAuthorizationSessions.consume(tx, id, "authorization-two"); return null; }));
        assertTrue(restarted.loadDeferredContext(request).isGenerated());
        // 迟到saveContext不能恢复已消费的会话。
        sessions.saveContext(context(), request, new MockHttpServletResponse());
        assertTrue(restarted.loadDeferredContext(request).isGenerated());
    }
    @Test void revokeSurvivesNewInstanceAndCannotBeRecreatedByRestore() {
        var request = request(); var sessions = fresh(request); sessions.revokeContext(request);
        assertTrue(new LedgerPreAuthorizationSessions(store(INCARNATION, true)).loadDeferredContext(request).isGenerated());
        sessions.saveContext(context(), request, new MockHttpServletResponse());
        assertTrue(sessions.loadDeferredContext(request).isGenerated());
    }
    @Test void credentialFenceRejectsOldWorkerAndOldPreauthorizationAfterUnblock() {
        var request = request(); var admission = new LedgerCredentialAdmission(ledger); var proof = admission.capture(user);
        var sessions = fresh(request);
        admission.fence(1L, "0", true);
        assertThrows(BadCredentialsException.class, () -> admission.verified(user, proof));
        assertTrue(sessions.loadDeferredContext(request).isGenerated());
        admission.fence(1L, "0", false);
        assertThrows(BadCredentialsException.class, () -> admission.verified(user, proof));
        assertTrue(sessions.loadDeferredContext(request).isGenerated());
        assertDoesNotThrow(() -> admission.verified(user, admission.capture(user)));
    }
    @Test void twoNodesCannotConsumeTheSamePasswordProofTwice() throws Exception {
        fresh(request()); String grant = grant(); var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> consume(start, grant, "first")); var second = pool.submit(() -> consume(start, grant, "second"));
            start.countDown(); assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        }
    }
    @Test void accountRevocationInvalidatesOpenedPasswordProofEvenWithoutFormalSessions() {
        var request = request(); var sessions = fresh(request);
        ledger.transaction(tx -> { LedgerCredentialAdmission.invalidateCredentials(tx, 1L); return null; });
        assertTrue(sessions.loadDeferredContext(request).isGenerated());
    }
    private boolean consume(CountDownLatch start, String grant, String sid) throws Exception {
        assertTrue(start.await(5, TimeUnit.SECONDS));
        try { store(INCARNATION, true).transaction(tx -> { LedgerPreAuthorizationSessions.consume(tx, grant, sid); return null; }); return true; }
        catch (BadCredentialsException denied) { return false; }
    }
    private LedgerPreAuthorizationSessions fresh(MockHttpServletRequest request) {
        var admission = new LedgerCredentialAdmission(ledger); admission.verified(user, admission.capture(user));
        var sessions = new LedgerPreAuthorizationSessions(ledger); sessions.saveContext(context(), request, new MockHttpServletResponse()); return sessions;
    }
    private String grant() { return ledger.transaction(tx -> tx.digest(LedgerTokenKind.PREAUTH_SESSION.getValue(), SESSION)); }
    private MockHttpServletRequest request() {
        var request = new MockHttpServletRequest(); request.setSession(new MockHttpSession(new MockServletContext(), SESSION));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request)); return request;
    }
    private SecurityContext context() { var value = SecurityContextHolder.createEmptyContext(); value.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities())); return value; }

    @Test void passwordDecisionSurvivesPreauthorizationRestartAndRejectsClientOverrides() {
        var request = request();
        var marker = "reserve|2020-01-01T00:00:00Z|" + "a".repeat(64) + "|-";
        var admission = new LedgerCredentialAdmission(ledger);
        var iam = user.toBuilder().meta(Map.of(com.ingot.framework.commons.model.security.CredentialGrace.META, marker)).build();
        admission.verifiedPassword(iam, admission.capture(iam));
        new LedgerPreAuthorizationSessions(ledger).saveContext(context(), request, new MockHttpServletResponse());
        var next = request();
        next.addParameter(LedgerCredentialAdmission.WINDOW, "current");
        assertNotNull(new LedgerPreAuthorizationSessions(store(INCARNATION, true)).loadDeferredContext(next).get());
        assertEquals(marker, LedgerCredentialAdmission.requestAttribute(LedgerCredentialAdmission.WINDOW));
        admission.verified(iam, admission.capture(iam));
        assertNull(LedgerCredentialAdmission.requestAttribute(LedgerCredentialAdmission.WINDOW));
    }
}
