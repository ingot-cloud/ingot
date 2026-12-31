package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import java.util.*;

import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.security.LedgerStorageMode;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>同一组登录、切换、恢复、并发、资源与退出契约在双读新写下逐项复验。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class LedgerCompactBffIntegrationTest extends LedgerBffTransactionsIntegrationTest {
    private boolean enabled = true;

    @Override boolean compactWriter() { return enabled; }

    @Test
    void platformIdentityWithoutTenantSurvivesActivationRecoveryAndLogout() {
        appId = com.ingot.framework.commons.constants.BffConstants.APP_PLATFORM;
        domain = com.ingot.framework.commons.model.iam.AuthorizationDomain.PLATFORM;
        connectBff();
        newBinding();
        var current = login(null, "1");
        assertCompact(current);
        assertNull(readCookie(current).getTenantId());
        assertEquals(domain.getValue(), recover(current).getDomain());
        var logout = command(BffLedgerAction.LOGOUT);
        logout.setContextVersion(current.getTransactionId());
        assertTrue(bff.execute(logout).isAccepted());
        assertNull(readCookie(current));
        assertTrue(LedgerBffPayloads.completion(operation(current).payload()).erased());
    }

    @Test
    void cancelledCandidateForgetsSecretsAndCorruptOrUnknownResultCannotBeDelivered() {
        var pending = unknownLogin();
        assertTrue(bff.execute(command(BffLedgerAction.LOGOUT)).isAccepted());
        var failed = row(LedgerTable.OPERATION, pending.transaction().getTransactionId());
        var data = new LedgerOperationCodec().decode(failed.payload());
        assertNull(data.getSessionJson());
        assertNull(data.getIssued());
        assertFalse(failed.payload().contains(pending.session().getSessionId()));
        assertFalse(failed.payload().contains(pending.session().getAccessToken()));
        newBinding();
        var active = login("2", "1");
        var completed = operation(active);
        assertThrows(IllegalStateException.class,
                () -> new LedgerOperationCodec().decode(completed.payload().replace("result-v2:", "result-v3:")));
        assertThrows(IllegalStateException.class, () -> LedgerBffPayloads.completion("bff-result-v2:null"));
        assertEquals(1, jdbc.update("UPDATE auth_security_operation SET version=version+1 WHERE id=?", completed.id()));
        assertThrows(RuntimeException.class, () -> recover(active));
    }

    @Test
    void expiredSignedCandidateIsRevokedBeforeRemovingItsOriginalResponse() {
        var pending = unknownLogin();
        var session = row(LedgerTable.SESSION, pending.session().getSid());
        var op = row(LedgerTable.OPERATION, pending.transaction().getTransactionId());
        ledger.transaction(tx -> {
            bff.expireCandidate(tx, session, op);
            assertTrue(op.equals(tx.read(LedgerTable.OPERATION, op.id(), false).orElseThrow()));
            var expired = new LedgerEntry(op.id(), op.version() + 1, tx.now().minusSeconds(1), op.payload(), op.fields());
            assertTrue(tx.compareAndSet(LedgerTable.OPERATION, op.version(), expired));
            bff.expireCandidate(tx, session, expired);
            return null;
        });
        assertEquals(LedgerLifecycle.REVOKED.getValue(), row(LedgerTable.SESSION, session.id()).fields().get(LedgerField.STATUS));
        var closed = row(LedgerTable.OPERATION, op.id());
        assertEquals(BffLoginStage.EXPIRED.getValue(), closed.fields().get(LedgerField.STATUS));
        assertFalse(closed.payload().contains(pending.session().getAccessToken()));
        assertNull(new LedgerOperationCodec().decode(closed.payload()).getIssued());
    }

    private LedgerEntry row(LedgerTable table, String id) {
        return ledger.transaction(tx -> tx.read(table, id, false).orElseThrow());
    }

    private LedgerEntry operation(BffSession value) {
        return row(LedgerTable.OPERATION, value.getTransactionId());
    }

    private void assertCompact(BffSession value, String... excluded) {
        var op = operation(value);
        var completion = LedgerBffPayloads.completion(op.payload());
        assertFalse(completion.erased());
        assertEquals(value.getSessionId(), completion.recoverableCookie());
        var digest = ledger.digest("bff-cookie:" + value.getAppId(), value.getSessionId());
        assertEquals(digest, completion.reference().cookieDigest());
        var token = row(LedgerTable.TOKEN, digest);
        assertNotNull(LedgerBffPayloads.cookie(token));
        var both = op.payload() + token.payload();
        assertFalse(token.payload().contains(value.getSessionId()));
        assertEquals(1, both.split(value.getSessionId(), -1).length - 1);
        for (String secret : Arrays.asList(value.getAccessToken(), value.getRefreshToken(), value.getBindingId(),
                "sessionJson", "transactionJson", "issued", "switchRequest", "accessToken", "refreshToken"))
            if (secret != null) assertFalse(both.contains(secret));
        for (String secret : excluded) assertFalse(both.contains(secret));
    }

    @Test
    void activatedCredentialsOnlyLiveInAuthorizationAndRotationRechecksOriginalRegistration() {
        withRefresh = true;
        var initial = login("2", "1");
        assertNotNull(initial.getRefreshToken());
        assertCompact(initial);
        var original = operation(initial);
        var base = authorizations.findByToken(initial.getRefreshToken(), OAuth2TokenType.REFRESH_TOKEN);
        Instant end = base.getAccessToken().getToken().getExpiresAt();
        String access = random(), refresh = random();
        authorizations.save(OAuth2Authorization.from(base)
                .token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, access, Instant.now(), end, Set.of("system")))
                .refreshToken(new OAuth2RefreshToken(refresh, Instant.now(), end)).build());
        assertNull(authorizations.findByToken(initial.getRefreshToken(), OAuth2TokenType.REFRESH_TOKEN));
        assertEquals(refresh, readCookie(initial).getRefreshToken());
        var restored = recover(initial);
        assertEquals(access, restored.getAccessToken());
        assertEquals(initial.getSessionId(), restored.getSessionId());
        assertTrue(original.equals(operation(initial)));
        var digest = LedgerBffPayloads.completion(original.payload()).reference().accessDigest();
        assertEquals(1, jdbc.update("DELETE FROM auth_security_token WHERE id=?", digest));
        assertNotNull(readCookie(initial));
        assertThrows(BizException.class, () -> recover(initial));
    }

    @Test
    void switchReplacesSourceProofAndErasesPreviousRecoverableCookie() {
        var first = login("2", "1");
        var pending = prepareSwitch(first, "3");
        var staged = row(LedgerTable.OPERATION, pending.transaction().getTransactionId());
        assertTrue(staged.payload().contains(first.getAccessToken()));
        var result = finish(pending);
        assertCompact(result, first.getSessionId(), first.getAccessToken());
        assertTrue(LedgerBffPayloads.completion(operation(first).payload()).erased());
        assertEquals(result.getSessionId(), recover(result).getSessionId());
        assertThrows(BizException.class, () -> recover(first));
    }

    @Test
    void deferredFirstHistoricalRowIsRetriedOnNextSweep() {
        var result = login("2", "1");
        endRecovery(result, 120);
        var worker = org.mockito.Mockito.spy(bff);
        org.mockito.Mockito.doReturn(false).doCallRealMethod().when(worker)
                .eraseExpired(org.mockito.Mockito.any(), org.mockito.Mockito.any());
        var controls = new LedgerProperties();
        controls.setRecoveryErasureEnabled(true);
        var task = new LedgerRecoveryErasure(ledger, worker, controls);
        task.sweep();
        assertFalse(LedgerBffPayloads.completion(operation(result).payload()).erased());
        task.sweep();
        assertTrue(LedgerBffPayloads.completion(operation(result).payload()).erased());
    }

    @Test
    void erasedReferenceCannotUseCookieInPlaceOfOriginalAccessIndex() {
        var result = login("2", "1");
        var due = endRecovery(result);
        assertEquals(Boolean.TRUE, ledger.transaction(tx -> bff.eraseExpired(tx, due)));
        var erased = operation(result);
        var ref = LedgerBffPayloads.completion(erased.payload()).reference();
        var invalid = new LedgerEntry(erased.id(), erased.version(), erased.expiresAt(),
                erased.payload().replace(ref.accessDigest(), ref.cookieDigest()), erased.fields());
        assertNotEquals(erased.payload(), invalid.payload());
        ledger.transaction(tx -> {
            var group = new LedgerRetentionGroup(tx, tx.now().plusSeconds(400L * 86400), () -> false);
            var blocked = assertThrows(LedgerRetentionGroup.Protected.class,
                    () -> group.inspect(LedgerTable.OPERATION, invalid, null));
            assertEquals("missing", blocked.getMessage());
            return null;
        });
    }

    private LedgerEntry endRecovery(BffSession result) {
        return endRecovery(result, 1);
    }

    private LedgerEntry endRecovery(BffSession result, int secondsAgo) {
        return ledger.transaction(tx -> {
            var root = tx.read(LedgerTable.CONTEXT, result.getRootId(), true).orElseThrow();
            var op = tx.read(LedgerTable.OPERATION, result.getTransactionId(), true).orElseThrow();
            var context = new LedgerContextCodec().decode(root.payload());
            var end = tx.now().minusSeconds(secondsAgo);
            context.setRecoveryExpiresAt(end);
            var fields = new EnumMap<>(op.fields());
            fields.put(LedgerField.RECOVERY_EXPIRES_AT, end.toString());
            if (context.getDeliveredAt() != null) {
                context.setDeliveredAt(end.minusSeconds(1));
                fields.put(LedgerField.DELIVERED_AT, context.getDeliveredAt().toString());
            }
            assertTrue(tx.compareAndSet(LedgerTable.CONTEXT, root.version(), new LedgerEntry(root.id(),
                    root.version() + 1, root.expiresAt(), new LedgerContextCodec().encode(context), root.fields())));
            var due = new LedgerEntry(op.id(), op.version() + 1, op.expiresAt(), op.payload(), fields);
            assertTrue(tx.compareAndSet(LedgerTable.OPERATION, op.version(), due));
            return due;
        });
    }

    @Test
    void erasurePreservesDeliveryDeadlineIdentityAndLateLogoutAfterRestart() {
        var result = login("2", "1");
        var due = endRecovery(result);
        ledger.transaction(tx -> {
            var group = new LedgerRetentionGroup(tx, due.expiresAt().plusSeconds(86400), () -> false);
            var protectedRow = assertThrows(LedgerRetentionGroup.Protected.class,
                    () -> group.inspect(LedgerTable.OPERATION, due, null));
            assertEquals("recovery", protectedRow.getMessage());
            return null;
        });
        var controls = new LedgerProperties();
        var task = new LedgerRecoveryErasure(ledger, bff, controls);
        task.sweep();
        assertTrue(due.equals(operation(result)));
        assertThrows(BizException.class, () -> recover(result));
        controls.setRecoveryErasureEnabled(true);
        task.sweep();
        new LedgerRecoveryErasure(store(INCARNATION, true), bff, controls).sweep();
        var erased = operation(result);
        assertEquals(due.version() + 1, erased.version());
        assertEquals(due.expiresAt(), erased.expiresAt());
        assertEquals(due.fields(), erased.fields());
        assertTrue(LedgerBffPayloads.completion(erased.payload()).erased());
        assertFalse(erased.payload().contains(result.getSessionId()));
        assertEquals(result.getAccessToken(), readCookie(result).getAccessToken());
        assertThrows(BizException.class, () -> recover(result));
        newBinding();
        var fresh = login("3", "2");
        var late = command(BffLedgerAction.LOGOUT);
        late.setContextVersion(result.getTransactionId());
        late.setOldSessionId(result.getSessionId());
        assertTrue(bff.execute(late).isAccepted());
        assertTrue(bff.execute(late).isAccepted());
        assertNull(readCookie(result));
        assertNotNull(readCookie(fresh));
    }

    @Test
    void erasureRevokesOnlyUndeliveredAndCannotRaceAChangedOperation() {
        var result = finish(prepareLogin("2", "1", null));
        var stale = operation(result);
        var due = endRecovery(result);
        assertFalse(ledger.transaction(tx -> bff.eraseExpired(tx, stale)).booleanValue());
        assertTrue(due.equals(operation(result)));
        var controls = new LedgerProperties();
        controls.setRecoveryErasureEnabled(true);
        new LedgerRecoveryErasure(ledger, bff, controls).sweep();
        assertTrue(LedgerBffPayloads.completion(operation(result).payload()).erased());
        assertNotEquals(LedgerLifecycle.ACTIVE.getValue(), row(LedgerTable.SESSION, result.getSid()).fields().get(LedgerField.STATUS));
        assertNull(readCookie(result));
        assertThrows(BizException.class, () -> recover(result));
    }

    @Test
    void fileSessionAfterErasureUsesLiveAuthorization() {
        String device = random();
        var result = finish(prepareLogin("2","1",null,device));
        var confirm = command(BffLedgerAction.CONFIRM);
        confirm.setDeviceFingerprint(device);
        confirm.setSession(result);
        assertTrue(bff.execute(confirm).isAccepted());
        var due = endRecovery(result);
        assertTrue(ledger.transaction(tx -> bff.eraseExpired(tx, due)).booleanValue());
        assertEquals(result.getAccessToken(), fileRead(fileRequest(result, device, result.getTransactionId())).accessToken());
    }

    @Test
    void missingProofProtectsResultAndStopsNewCompactWrites() {
        var result = login("2", "1");
        var due = endRecovery(result);
        String digest = LedgerBffPayloads.completion(due.payload()).reference().cookieDigest();
        assertEquals(1, jdbc.update("DELETE FROM auth_security_token WHERE id=?", digest));
        var controls = new LedgerProperties();
        controls.setRecoveryErasureEnabled(true);
        new LedgerRecoveryErasure(ledger, bff, controls).sweep();
        assertTrue(due.equals(operation(result)));
        assertNull(readCookie(result));
        newBinding();
        assertFalse(LedgerBffPayloads.compact(operation(login("3", "2")).payload()));
    }

    @Test
    void mixedWritersPinOperationsAndDualReadSurvivesRewrapAndRollback() {
        enabled = false;
        connectBff();
        var pending = prepareLogin("2", "1", null);
        enabled = true;
        connectBff();
        var legacy = finish(pending);
        assertFalse(LedgerBffPayloads.compact(operation(legacy).payload()));
        assertEquals(legacy.getSessionId(), recover(legacy).getSessionId());
        newBinding();
        var current = login("3", "2");
        assertCompact(current);
        var original = operation(current);
        var next = prepareLogin("4", "3", null);
        enabled = false;
        var crypto = new LedgerCryptography("next", Map.of("test", key(1), "next", key(3)), key(2));
        ledger = new JdbcSecurityLedger(jdbc, new DataSourceTransactionManager(dataSource),
                new LedgerStorageGuard(jdbc, LedgerStorageMode.STANDALONE), crypto, INCARNATION);
        for (var table : List.of(LedgerTable.TOKEN, LedgerTable.OPERATION, LedgerTable.SESSION,
                LedgerTable.CONTEXT, LedgerTable.BINDING)) {
            var batch = ledger.rewrap(table, 50, 50);
            assertEquals(0, batch.invalid());
            assertTrue(batch.changed() > 0);
            assertEquals(0, ledger.rewrap(table, 50, 50).changed());
        }
        connectBff();
        assertTrue(original.equals(operation(current)));
        assertNotNull(readCookie(legacy));
        assertEquals(current.getSessionId(), recover(current).getSessionId());
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> store("ledger-test-authority-0002", true).transaction(tx -> true));
        assertFalse(LedgerBffPayloads.compact(operation(finish(next)).payload()));
        assertTrue(LedgerBffPayloads.completion(operation(current).payload()).erased());
    }

    private String key(int number) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) number);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
