package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import java.util.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationCode;

/**
 * <p>持久任务租约：完成原授权候选或回收未交付身份，任何分支都不重新签名。</p>
 * @author jy
 * @since 1.0.0
 */
@Slf4j @RequiredArgsConstructor
public final class LedgerReconciler {
    private static final int BATCH = 100;
    private static final int AUDIT_BATCH = 10;
    private static final int PROJECTION_BATCH = 20;
    private static final long AUDIT_RETRY_SECONDS = 60;
    /** 独立审计调度器，不与身份提交/清理共用阻塞线程。 */
    /** Redis派生数据独立消费，不占身份或审计调度线程。 */
    public static final String PROJECTION_SCHEDULER = "securityLedgerProjectionScheduler";
    public static final String AUDIT_SCHEDULER = "securityLedgerAuditScheduler";
    private static final long LEASE_SECONDS = 30;
    private static final long RETRY_SECONDS = 5;
    /** 后台收敛周期，毫秒。 */
    public static final long INTERVAL_MILLIS = 1000;
    private final JdbcSecurityLedger ledger;
    private final LedgerAuthorizations authorizations;
    private final LedgerBffTransactions bff;
    private final LedgerAuthorizationCodec codec;
    private final LedgerMutationFences mutations;
    private final LedgerAuditOutbox audit;
    private final LedgerProjections projections;
    private final LedgerOperationCodec operations = new LedgerOperationCodec();
    private final LedgerContextCodec contexts = new LedgerContextCodec();

    /** 各节点有界扫描并通过fence领取，故障保留任务。 */
    @Scheduled(fixedDelay = INTERVAL_MILLIS)
    public void reconcile() { reconcile(LedgerOutboxQueue.SECURITY, BATCH); }
    /** 审计独立有界消费；远端故障只增加本通道积压。 */
    @Scheduled(fixedDelay = INTERVAL_MILLIS, scheduler = AUDIT_SCHEDULER)
    public void reconcileAudit() { reconcile(LedgerOutboxQueue.AUDIT, AUDIT_BATCH); }
    /** 缓存失败仅影响可重建派生数据。 */
    @Scheduled(fixedDelay = INTERVAL_MILLIS, scheduler = PROJECTION_SCHEDULER)
    public void reconcileProjections() { reconcile(LedgerOutboxQueue.PROJECTION, PROJECTION_BATCH); }
    private void reconcile(LedgerOutboxQueue queue, int batch) {
        List<String> ids;
        try {
            ids = ledger.transaction(tx -> {
                var result = new ArrayList<String>();
                for (var state : new LedgerOutboxStatus[]{LedgerOutboxStatus.PENDING, LedgerOutboxStatus.RUNNING})
                    tx.dueOutbox(state, batch, queue).stream()
                            .filter(row -> due(row, tx.now())).map(LedgerEntry::id).forEach(result::add);
                return result;
            });
        } catch (RuntimeException exception) { log.warn("[SecurityLedger] reconciliation authority unavailable"); return; }
        for (String id : ids) {
            LedgerEntry claimed = claim(id);
            if (claimed == null) continue;
            try { finish(claimed, converge(claimed.payload())); }
            catch (RuntimeException exception) {
                try { finish(claimed, Instant.now().plusSeconds(queue == LedgerOutboxQueue.AUDIT ? AUDIT_RETRY_SECONDS : RETRY_SECONDS)); }
                catch (RuntimeException unavailable) { /* 已持久租约到期后由另一节点接管。 */ }
                log.warn("[SecurityLedger] reconciliation retained for retry");
            }
        }
    }
    private LedgerEntry claim(String id) {
        try {
            return ledger.transaction(tx -> {
                var row = tx.read(LedgerTable.OUTBOX, id, true).orElse(null);
                if (row == null || !due(row, tx.now())) return null;
                var fields = fields(row); fields.put(LedgerField.STATUS, LedgerOutboxStatus.RUNNING.getValue());
                fields.put(LedgerField.LEASE_FENCE, Long.toString(Math.addExact(Long.parseLong(fields.get(LedgerField.LEASE_FENCE)), 1)));
                fields.put(LedgerField.ATTEMPTS, Long.toString(Math.addExact(Long.parseLong(fields.get(LedgerField.ATTEMPTS)), 1)));
                fields.put(LedgerField.LEASE_UNTIL, tx.now().plusSeconds(LEASE_SECONDS).toString());
                var next = new LedgerEntry(row.id(), row.version() + 1, row.expiresAt(), row.payload(), fields);
                return tx.compareAndSet(LedgerTable.OUTBOX, row.version(), next) ? next : null;
            });
        } catch (RuntimeException exception) { return null; }
    }
    private Instant converge(String sid) {
        if (sid.startsWith(LedgerProjections.OUTBOX_PREFIX)) { projections.deliver(sid); return null; }
        if (sid.startsWith(LedgerAuditOutbox.TASK_PREFIX)) { audit.deliver(sid); return null; }
        if (sid.startsWith(LedgerMutationFences.TASK_PREFIX))
            return mutations.reconcile(sid) ? null : Instant.now().plusSeconds(RETRY_SECONDS);
        var row = ledger.transaction(tx -> tx.read(LedgerTable.SESSION, sid, false).orElse(null));
        if (row == null) return null;
        var state = LedgerLifecycle.getEnum(row.fields().get(LedgerField.STATUS));
        if (state == LedgerLifecycle.RETIRED || state == LedgerLifecycle.REVOKED || state == LedgerLifecycle.EXPIRED) return null;
        var authorization = codec.decode(row.payload()).authorization();
        String operationId = authorization.getAttribute(LedgerAuthorizations.OPERATION);
        if (state == LedgerLifecycle.PENDING && operationId != null) {
            var operation = ledger.transaction(tx -> tx.read(LedgerTable.OPERATION, operationId, false).orElse(null));
            if (operation == null || !operation.expiresAt().isAfter(Instant.now()) || terminal(operation)) {
                authorizations.revoke(sid); return null;
            }
            if (operations.decode(operation.payload()).getIssued() != null) bff.completeCandidate(operationId);
            return Instant.now().plusSeconds(RETRY_SECONDS);
        }
        if (state == LedgerLifecycle.PENDING && authorization.getAccessToken() == null
                && AuthorizationGrantType.AUTHORIZATION_CODE.equals(authorization.getAuthorizationGrantType())) {
            var code = authorization.getToken(OAuth2AuthorizationCode.class);
            if (code != null) {
                Instant deadline = pendingCodeDeadline(row, code);
                if (deadline != null) return deadline;
                // 换码会推进会话版本并登记新任务，旧清理记录只能撤销原版本。
                authorizations.revokeObserved(sid, row.version());
                return null;
            }
        }
        if (row.expiresAt() != null && !row.expiresAt().isAfter(Instant.now())) { authorizations.revoke(sid); return null; }
        var root = ledger.transaction(tx -> tx.read(LedgerTable.CONTEXT, row.fields().get(LedgerField.ROOT_ID), false).orElse(null));
        if (root == null || !LedgerLifecycle.ACTIVE.getValue().equals(root.fields().get(LedgerField.STATUS))) { authorizations.revoke(sid); return null; }
        if (root.fields().containsKey(LedgerField.APP_ID)) {
            var delivery = contexts.decode(root.payload());
            if (delivery.getDeliveredAt() == null) {
                if (!delivery.getRecoveryExpiresAt().isAfter(Instant.now())) { authorizations.revoke(sid); return null; }
                return delivery.getRecoveryExpiresAt();
            }
        }
        return row.expiresAt();
    }
    private Instant pendingCodeDeadline(LedgerEntry session, OAuth2Authorization.Token<OAuth2AuthorizationCode> code) {
        if (code.isInvalidated() || code.getToken().getExpiresAt() == null || session.expiresAt() == null) return null;
        return ledger.transaction(tx -> {
            var root = tx.read(LedgerTable.CONTEXT, session.fields().get(LedgerField.ROOT_ID), false).orElse(null);
            if (root == null || !LedgerLifecycle.PENDING.getValue().equals(root.fields().get(LedgerField.STATUS))
                    || root.fields().containsKey(LedgerField.APP_ID)
                    || !session.id().equals(root.fields().get(LedgerField.CURRENT_SID)) || root.expiresAt() == null) return null;
            // 独立 OAuth 授权码在换码前合法处于 PENDING，清理等待原有最早截止。
            Instant deadline = code.getToken().getExpiresAt();
            if (session.expiresAt().isBefore(deadline)) deadline = session.expiresAt();
            if (root.expiresAt().isBefore(deadline)) deadline = root.expiresAt();
            return deadline.isAfter(tx.now()) ? deadline : null;
        });
    }
    private void finish(LedgerEntry claimed, Instant nextAt) {
        ledger.transaction(tx -> {
            var current = tx.read(LedgerTable.OUTBOX, claimed.id(), true).orElse(null);
            if (current == null || current.version() != claimed.version()
                    || !current.fields().get(LedgerField.LEASE_FENCE).equals(claimed.fields().get(LedgerField.LEASE_FENCE))) return null;
            var fields = fields(current); fields.put(LedgerField.STATUS, (nextAt == null ? LedgerOutboxStatus.DONE : LedgerOutboxStatus.PENDING).getValue());
            fields.remove(LedgerField.LEASE_UNTIL); fields.put(LedgerField.AVAILABLE_AT, (nextAt == null ? tx.now() : nextAt).toString());
            tx.compareAndSet(LedgerTable.OUTBOX, current.version(), new LedgerEntry(current.id(), current.version() + 1, current.expiresAt(), current.payload(), fields)); return null;
        });
    }
    private boolean due(LedgerEntry row, Instant now) {
        return LedgerOutboxStatus.RUNNING.getValue().equals(row.fields().get(LedgerField.STATUS))
                ? !Instant.parse(row.fields().get(LedgerField.LEASE_UNTIL)).isAfter(now)
                : LedgerOutboxStatus.PENDING.getValue().equals(row.fields().get(LedgerField.STATUS)) && !Instant.parse(row.fields().get(LedgerField.AVAILABLE_AT)).isAfter(now);
    }
    private boolean terminal(LedgerEntry row) {
        String state = row.fields().get(LedgerField.STATUS);
        return com.ingot.framework.commons.model.bff.BffLoginStage.FAILED.getValue().equals(state)
                || com.ingot.framework.commons.model.bff.BffLoginStage.EXPIRED.getValue().equals(state);
    }
    private EnumMap<LedgerField, String> fields(LedgerEntry row) { var result = new EnumMap<LedgerField, String>(LedgerField.class); result.putAll(row.fields()); return result; }
}
