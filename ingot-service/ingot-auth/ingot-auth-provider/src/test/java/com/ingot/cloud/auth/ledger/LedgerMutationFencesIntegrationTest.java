package com.ingot.cloud.auth.ledger;

import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties;
import java.security.Principal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import com.ingot.framework.commons.model.iam.*;
import com.ingot.framework.commons.model.security.*;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.authentication.AuthenticatedMemberBinder;
import com.ingot.framework.security.oauth2.server.authorization.session.concurrency.SessionConcurrencyRule;
import org.junit.jupiter.api.*;
import org.springframework.security.authentication.*;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.client.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * <p>真实MySQL验证跨库阻断、同一操作恢复和旧凭据派生栅栏；IAM终态为显式fixture。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerMutationFencesIntegrationTest extends LedgerMysqlFixture {
    private LedgerAuthorizations authorizations;
    private LedgerCredentialAdmission admission;
    private LedgerMutationFences mutations;
    private RegisteredClient client;
    private InUser user;
    private Map<String, Long> proof;
    private final AtomicReference<SecurityMutationResult> result = new AtomicReference<>();

    @BeforeEach void prepare() {
        client = RegisteredClient.withId("registered").clientId("client")
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                .redirectUri("https://example.test/callback").scope("system").build();
        var clients = new InMemoryRegisteredClientRepository(client);
        authorizations = new LedgerAuthorizations(ledger, new LedgerAuthorizationCodec(clients), clients,
                mock(AuthenticatedMemberBinder.class), ignored -> SessionConcurrencyRule.unlimited(), Set.of());
        admission = new LedgerCredentialAdmission(ledger);
        user = InUser.stateless(1L, 2L, "client", "0", UserTypeEnum.ADMIN.getValue(), "account", List.of(), List.of(11L), Map.of())
                .toBuilder().authorizationContext(new AuthorizationContext(AuthorizationDomain.TENANT, "2", "1", "1002")).build();
        proof = admission.capture(user);
        mutations = new LedgerMutationFences(ledger, authorizations, ignored -> result.get());
    }
    @Test void codeWithoutOnlineSnapshotUsesTrustedPrincipalAndIsDeniedAfterFence() {
        Instant now = Instant.now();
        var before = OAuth2Authorization.withRegisteredClient(client).id("code-only").principalName(user.getUsername())
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).authorizedScopes(Set.of("system"))
                .attribute(Principal.class.getName(), UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities()))
                .attribute(LedgerCredentialAdmission.PROOF_ATTRIBUTE, proof)
                .token(new OAuth2AuthorizationCode("fixture-code", now, now.plusSeconds(60))).build();
        authorizations.save(before);
        var kind = new OAuth2TokenType(org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames.CODE);
        assertNotNull(authorizations.findByToken("fixture-code", kind));
        mutations.block(request());
        assertNull(authorizations.findByToken("fixture-code", kind));
    }
    @Test void unknownAndNonterminalResultsNeverUnblockEvenAfterDeadline() {
        var request = request(); mutations.block(request);
        assertThrows(BadCredentialsException.class, () -> admission.capture(user));
        assertThrows(org.springframework.dao.DataAccessException.class, () -> mutations.reconcile(task(request)));
        result.set(new SecurityMutationResult(request, SecurityMutationStatus.PREPARED, 1));
        assertFalse(mutations.reconcile(task(request)));
        assertThrows(BadCredentialsException.class, () -> admission.capture(user));
        // 重复阻断不推进epoch、不产生另一任务。
        var before = scopes(); mutations.block(request); assertEquals(before, scopes());
    }
    @Test void rollbackReleasesOnlyAtNewEpochAndLateTerminalCannotClearNextOwner() {
        var first = request(); mutations.block(first);
        result.set(new SecurityMutationResult(first, SecurityMutationStatus.ROLLED_BACK, 2));
        assertTrue(mutations.reconcile(task(first)));
        var fresh = admission.capture(user); assertNotEquals(proof, fresh);
        ledger.transaction(tx -> { assertThrows(BadCredentialsException.class, () -> LedgerCredentialAdmission.validate(tx, user, proof)); return null; });
        var before = scopes(); mutations.block(first); assertEquals(before, scopes());
        var second = request(); mutations.block(second);
        assertTrue(mutations.reconcile(task(first)));
        assertThrows(BadCredentialsException.class, () -> admission.capture(user));
    }
    @Test void existingTenantRevocationAndGlobalDerivationKeepSeparateBoundaries() {
        authorizations.save(authorization("sid-A", user, "at-A", "rt-A"));
        var other = user.toBuilder().tenantId(3L).authorizationContext(new AuthorizationContext(AuthorizationDomain.TENANT, "3", "1", "1003")).build();
        authorizations.save(authorization("sid-C", other, "at-C", "rt-C"));
        var pendingRefresh = authorizations.findByToken("rt-C", OAuth2TokenType.REFRESH_TOKEN);
        var request = request(); mutations.block(request);
        assertTrue(authorizations.resolveAccessToken("at-A", "sid-A").isEmpty());
        assertTrue(authorizations.resolveAccessToken("at-C", "sid-C").isPresent());
        assertNull(authorizations.findByToken("rt-C", OAuth2TokenType.REFRESH_TOKEN));
        assertThrows(BadCredentialsException.class, () -> authorizations.save(OAuth2Authorization.from(pendingRefresh)
                .refreshToken(new OAuth2RefreshToken("late-rt", Instant.now(), Instant.now().plusSeconds(30))).build()));
        assertThrows(BadCredentialsException.class, () -> authorizations.validateDerivation("sid-C"));
        result.set(new SecurityMutationResult(request, SecurityMutationStatus.COMMITTED, 1)); assertTrue(mutations.reconcile(task(request)));
        assertNull(authorizations.findByToken("rt-C", OAuth2TokenType.REFRESH_TOKEN));
        assertTrue(authorizations.resolveAccessToken("at-C", "sid-C").isPresent());
    }
    @Test void wrongDigestOrAnotherOperationResultCannotReleaseBlockedAccount() {
        var request = request(); mutations.block(request);
        result.set(new SecurityMutationResult(request(), SecurityMutationStatus.COMMITTED, 1));
        assertThrows(org.springframework.dao.DataAccessException.class, () -> mutations.reconcile(task(request)));
        assertThrows(org.springframework.dao.DataAccessException.class, () -> mutations.block(new SecurityMutationRequest(request.id(), 9L,
                request.userType(), request.tenantId(), request.expectedVersion(), request.type(), request.requestDigest(), request.deadline())));
        assertThrows(BadCredentialsException.class, () -> admission.capture(user));
    }
    @Test void ordinaryRevocationCannotUnblockPendingMutationAndSecondOwnerIsRefused() {
        var first = request(); mutations.block(first); authorizations.revokeUser(2L, null, 1L);
        assertThrows(org.springframework.dao.DataAccessException.class, () -> mutations.block(request()));
        assertThrows(BadCredentialsException.class, () -> admission.capture(user));
        result.set(new SecurityMutationResult(first, SecurityMutationStatus.COMMITTED, 1));
        assertTrue(mutations.reconcile(task(first))); assertNotEquals(proof, admission.capture(user));
    }

    @Test void afterDoneLostConfirmationAndExpiredLeaseOnlyRetryOriginalProof() {
        var settings = new SecurityRetentionProperties();
        settings.setProofWritesEnabled(true);
        settings.setConfirmationEnabled(true);
        settings.setMode(SecurityRetentionProperties.Mode.PAUSED);
        var fences = new LedgerMutationFences(ledger, authorizations, ignored -> result.get(), settings);
        var request = request();
        fences.block(request);
        var worker = new LedgerReconciler(ledger, authorizations, null, null, fences, null, null, settings);
        result.set(new SecurityMutationResult(request, SecurityMutationStatus.COMMITTED, 1));
        worker.reconcile();
        String id = ledger.transaction(tx -> tx.digest("ledger-iam-mutation", request.id()));
        var before = scopes();
        assertNotEquals(proof, admission.capture(user));
        var first = new LedgerMutationConfirmations(ledger, fences, ignored -> { throw new IllegalStateException(); }, settings);
        var second = new LedgerMutationConfirmations(ledger, fences, ignored -> null, settings);
        var claim = first.claim();
        assertNotNull(claim);
        assertNull(second.claim());
        var declaration = LedgerMutationProof.read(claim).confirmation();
        assertTrue(declaration.matches(result.get()));
        var receipt = new SecurityMutationConfirmation.Receipt(declaration, declaration.floor(105));
        assertThrows(IllegalArgumentException.class, () -> first.acknowledge(claim,
                new SecurityMutationConfirmation.Receipt(declaration, declaration.floor(90).minus(1, ChronoUnit.MICROS))));
        ledger.transaction(tx -> {
            var fields = new EnumMap<>(claim.fields());
            fields.put(LedgerField.LEASE_UNTIL, tx.now().minusSeconds(1).toString());
            assertTrue(tx.compareAndSet(LedgerTable.OPERATION, claim.version(), new LedgerEntry(
                    id, claim.version() + 1, null, claim.payload(), fields)));
            return null;
        });
        var retried = second.claim();
        assertEquals(declaration, LedgerMutationProof.read(retried).confirmation());
        assertThrows(RuntimeException.class, () -> first.acknowledge(claim, receipt));
        second.acknowledge(retried, receipt);
        assertNull(first.claim());
        LedgerEntry acked = ledger.transaction(tx -> tx.read(LedgerTable.OPERATION, id, false).orElseThrow());
        assertEquals(receipt, LedgerMutationProof.read(acked).receipt());
        assertEquals(receipt.retainUntil(), acked.expiresAt());
        fences.block(request);
        worker.reconcile();
        assertEquals(before, scopes());
    }

    @Test void legacyTerminalRequiresMatchingDoneAndDurableRemoteResultBeforeBackfill() {
        var req = request();
        mutations.block(req);
        result.set(new SecurityMutationResult(req, SecurityMutationStatus.ROLLED_BACK, 2));
        new LedgerReconciler(ledger, authorizations, null, null, mutations, null, null).reconcile();
        var settings = new SecurityRetentionProperties();
        settings.setProofWritesEnabled(true);
        settings.setConfirmationEnabled(true);
        settings.setBackfillEnabled(true);
        var fences = new LedgerMutationFences(ledger, authorizations, ignored -> result.get(), settings);
        var captured = new AtomicReference<SecurityMutationConfirmation>();
        var confirmations = new LedgerMutationConfirmations(ledger, fences, value -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            captured.set(value);
            throw new IllegalStateException("reply lost");
        }, settings);
        confirmations.reconcile();
        confirmations.reconcile();
        assertNotNull(captured.get());
        assertTrue(settings.paused());
        LedgerEntry row = ledger.transaction(tx -> tx.read(LedgerTable.OPERATION,
                tx.digest("ledger-iam-mutation", req.id()), false).orElseThrow());
        assertEquals(captured.get(), LedgerMutationProof.read(row).confirmation());
        assertNull(row.expiresAt());
        assertNull(confirmations.claim());
    }

    @Test void readyRaisesOnlyDaysBeforeContactingAnOlderPeer() {
        var settings = new SecurityRetentionProperties();
        settings.setProofWritesEnabled(true);
        settings.setConfirmationEnabled(true);
        var fences = new LedgerMutationFences(ledger, authorizations, ignored -> result.get(), settings);
        var request = request();
        fences.block(request);
        result.set(new SecurityMutationResult(request, SecurityMutationStatus.COMMITTED, 1));
        new LedgerReconciler(ledger, authorizations, null, null, fences, null, null, settings).reconcile();
        String id = ledger.transaction(tx -> tx.digest("ledger-iam-mutation", request.id()));
        var original = ledger.transaction(tx -> LedgerMutationProof.read(tx.read(LedgerTable.OPERATION, id, false).orElseThrow()));
        assertEquals(90, original.confirmation().days());
        settings.setMutationDays(110);
        new LedgerMutationConfirmations(ledger, fences, c -> new SecurityMutationConfirmation.Receipt(c, c.floor(90)),
                settings).reconcile();
        assertFalse(settings.paused());
        var acked = ledger.transaction(tx -> LedgerMutationProof.read(tx.read(LedgerTable.OPERATION, id, false).orElseThrow()));
        assertEquals(original.extend(110).confirmation(), acked.confirmation());
        assertEquals(original.confirmation().floor(110), acked.cutoff());
        assertEquals(acked, acked.extend(90));
        var future = org.mockito.Mockito.spy(ledger);
        org.mockito.Mockito.doReturn(acked.cutoff().plus(365, ChronoUnit.DAYS)).when(future).now();
        new LedgerRetention(future, settings).clean();
        assertFalse(settings.paused());
        assertTrue(ledger.transaction(tx -> tx.read(LedgerTable.OPERATION, id, false).isPresent()).booleanValue());
    }

    @Test void absoluteConfirmedDeadlineDeletesOnlyAckedOperationAndItsOwnDoneTogether() {
        confirmedRetention(92, 90, false);
    }

    @Test void longerRetentionSurvivesRestartAndEventuallyReleasesOriginalProof() {
        confirmedRetention(92, 110, true);
    }

    @Test void oldReceiptAlreadyPastExtendedCutoffCanDrain() {
        confirmedRetention(112, 110, false);
    }

    private void confirmedRetention(int elapsed, int days, boolean protectedAfterRestart) {
        var settings = new SecurityRetentionProperties();
        settings.setProofWritesEnabled(true);
        settings.setConfirmationEnabled(true);
        settings.setCutoverAt(Instant.now());
        settings.setEnabled(Set.of(SecurityRetentionProperties.Kind.MUTATION));
        var fences = new LedgerMutationFences(ledger, authorizations, ignored -> result.get(), settings);
        var request = request();
        fences.block(request);
        result.set(new SecurityMutationResult(request, SecurityMutationStatus.COMMITTED, 1));
        new LedgerReconciler(ledger, authorizations, null, null, fences, null, null, settings).reconcile();
        var before = scopes();
        Instant done = Instant.now().minus(elapsed, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);
        var past = new SecurityMutationRequest(request.id(), request.accountId(), request.userType(), request.tenantId(),
                request.expectedVersion(), request.type(), request.requestDigest(), done.plusSeconds(1));
        // 固定独立的历史样本。以原协议编码、相同任务和版本重建已过期确认，数据库时钟保持真实。
        var proof = new SecurityMutationConfirmation(past, 1, SecurityMutationStatus.COMMITTED, INCARNATION, done, 90);
        var receipt = new SecurityMutationConfirmation.Receipt(proof, done.plus(91, ChronoUnit.DAYS));
        String id = ledger.transaction(tx -> {
            String operation = tx.digest("ledger-iam-mutation", request.id());
            var row = tx.read(LedgerTable.OPERATION, operation, true).orElseThrow();
            var task = tx.read(LedgerTable.OUTBOX, tx.digest("ledger-mutation-task", request.id()), true).orElseThrow();
            var fields = new EnumMap<>(task.fields());
            fields.put(LedgerField.AVAILABLE_AT, done.toString());
            assertTrue(tx.compareAndSet(LedgerTable.OUTBOX, task.version(), new LedgerEntry(task.id(), task.version() + 1,
                    null, LedgerMutationFences.TASK_PREFIX + new LedgerBffCodec().encode(past), fields)));
            var state = new EnumMap<>(row.fields());
            state.remove(LedgerField.LEASE_UNTIL);
            LedgerMutationProof.save(tx, row, state, new LedgerMutationProof(proof, receipt));
            return operation;
        });
        settings.setMutationDays(days);
        var job = new LedgerRetention(ledger, settings);
        job.clean();
        settings.setMode(SecurityRetentionProperties.Mode.OBSERVE);
        job.clean();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_operation WHERE id=?", Integer.class, id));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox WHERE operation_id=?", Integer.class, id));
        settings.setMode(SecurityRetentionProperties.Mode.ENFORCE);
        job.clean();
        if (protectedAfterRestart) {
            var row = ledger.transaction(tx -> tx.read(LedgerTable.OPERATION, id, false).orElseThrow());
            assertEquals(receipt, LedgerMutationProof.read(row).receipt());
            assertEquals(receipt.retainUntil().plus(20, ChronoUnit.DAYS), row.expiresAt());
            new LedgerRetention(ledger, settings).clean();
            settings.setMutationDays(90);
            new LedgerRetention(ledger, settings).clean();
            assertFalse(settings.paused());
            assertEquals(row, ledger.transaction(tx -> tx.read(LedgerTable.OPERATION, id, false).orElseThrow()));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox WHERE operation_id=?", Integer.class, id));
            var future = org.mockito.Mockito.spy(ledger);
            org.mockito.Mockito.doReturn(row.expiresAt()).when(future).now();
            new LedgerRetention(future, settings).clean();
            assertEquals(row, ledger.transaction(tx -> tx.read(LedgerTable.OPERATION, id, false).orElseThrow()));
            org.mockito.Mockito.doReturn(row.expiresAt().plus(1, ChronoUnit.MICROS)).when(future).now();
            new LedgerRetention(future, settings).clean();
        }
        job.clean();
        assertFalse(settings.paused());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_operation WHERE id=?", Integer.class, id));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox WHERE operation_id=?", Integer.class, id));
        assertThrows(RuntimeException.class, () -> fences.block(past));
        assertEquals(before, scopes());
    }

    @Test void pausedPhysicalJobDoesNotStopAuthenticationRevocationAndDurableAudit() {
        var settings = new SecurityRetentionProperties();
        settings.setMode(SecurityRetentionProperties.Mode.PAUSED);
        settings.setProofWritesEnabled(true);
        authorizations.save(authorization("active-sid", user, "active-at", "active-rt"));
        new LedgerRetention(ledger, settings).clean();
        assertTrue(authorizations.resolveAccessToken("active-at", "active-sid").isPresent());
        authorizations.revoke("active-sid");
        assertTrue(authorizations.resolveAccessToken("active-at", "active-sid").isEmpty());
        var accepted = new ArrayList<String>();
        var audit = new LedgerAuditOutbox(event -> accepted.add(event.getEventId()));
        var worker = new LedgerReconciler(ledger, authorizations, null, null, mutations, audit, null, settings);
        worker.reconcileAudit();
        assertFalse(accepted.isEmpty());
        for (String event : accepted) {
            LedgerEntry task = ledger.transaction(tx -> tx.read(LedgerTable.OUTBOX, event, false).orElseThrow());
            assertEquals(SecurityRetentionProperties.Kind.AUDIT, LedgerDelivery.verified(task).kind());
            assertEquals(event, LedgerAuditOutbox.decode(LedgerDelivery.verified(task).original()).getEventId());
        }
    }

    private SecurityMutationRequest request() {
        return new SecurityMutationRequest(UUID.randomUUID().toString(), 1L, UserTypeEnum.ADMIN, 2L, 0L,
                SecurityMutationType.PASSWORD_CHANGE, UUID.randomUUID().toString().replace("-", "").repeat(2), Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MICROS));
    }
    private String task(SecurityMutationRequest request) {
        return ledger.transaction(tx -> tx.read(LedgerTable.OUTBOX, tx.digest("ledger-mutation-task", request.id()), false).orElseThrow().payload());
    }
    private List<LedgerEntry> scopes() {
        return ledger.transaction(tx -> tx.find(LedgerTable.SCOPE, Map.of(LedgerField.SUBJECT_ID, "1"), 100, false));
    }
    private OAuth2Authorization authorization(String sid, InUser actual, String access, String refresh) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS), cutoff = now.plusSeconds(120);
        return OAuth2Authorization.withRegisteredClient(client).id(sid).principalName(actual.getUsername())
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).authorizedScopes(Set.of("system"))
                .attribute(Principal.class.getName(), UsernamePasswordAuthenticationToken.authenticated(actual, null, actual.getAuthorities()))
                .attribute(LedgerCredentialAdmission.PROOF_ATTRIBUTE, proof)
                .token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, access, now, cutoff, Set.of("system")))
                .refreshToken(new OAuth2RefreshToken(refresh, now, cutoff)).build();
    }
}
