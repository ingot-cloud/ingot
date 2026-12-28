package com.ingot.cloud.auth.ledger;

import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties;
import com.ingot.framework.commons.model.security.SecurityMutationResult;
import java.time.Instant;
import java.util.*;
import java.util.function.BooleanSupplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
    private final SecurityRetentionProperties retention;

    /** 兼容未启用新投递格式的独立装配。 */
    public LedgerReconciler(JdbcSecurityLedger ledger, LedgerAuthorizations authorizations, LedgerBffTransactions bff,
                            LedgerAuthorizationCodec codec, LedgerMutationFences mutations, LedgerAuditOutbox audit,
                            LedgerProjections projections) {
        this(ledger, authorizations, bff, codec, mutations, audit, projections, new SecurityRetentionProperties());
    }
    private final LedgerOperationCodec operations = new LedgerOperationCodec();
    private final LedgerClusterClaims clusterClaims = new LedgerClusterClaims();
    private final LedgerContextCodec contexts = new LedgerContextCodec();

    /** 各节点有界扫描并通过fence领取，故障保留任务。 */
    public void reconcile() { reconcileFixed(LedgerOutboxQueue.SECURITY); }
    /** 审计独立有界消费；远端故障只增加本通道积压。 */
    public void reconcileAudit() { reconcileFixed(LedgerOutboxQueue.AUDIT); }
    /** 缓存失败仅影响可重建派生数据。 */
    public void reconcileProjections() { reconcileFixed(LedgerOutboxQueue.PROJECTION); }

    private void reconcileFixed(LedgerOutboxQueue queue) {
        try {
            int count = 0;
            int page;
            do {
                page = processDue(queue, () -> true);
                count += page;
            } while (ledger.clusterOutbox && page == LedgerClusterClaims.SLOTS && count < batchLimit(queue));
        }
        catch (RuntimeException unavailable) { log.warn("[SecurityLedger] reconciliation authority unavailable"); }
    }

    static int batchLimit(LedgerOutboxQueue queue) {
        return switch (queue) {
            case SECURITY -> BATCH;
            case AUDIT -> AUDIT_BATCH;
            case PROJECTION -> PROJECTION_BATCH;
            case ALL -> throw new IllegalArgumentException("Expected one outbox queue");
        };
    }

    int processDue(LedgerOutboxQueue queue, BooleanSupplier acceptingClaims) {
        if (ledger.clusterOutbox)
            return clusterClaims.process(ledger, queue, acceptingClaims, row -> execute(queue, row));
        int batch = batchLimit(queue);
        List<String> ids = ledger.transaction(tx -> {
            var result = new ArrayList<>(tx.dueOutboxIds(LedgerOutboxStatus.PENDING, batch, queue));
            result.addAll(tx.dueOutboxIds(LedgerOutboxStatus.RUNNING, batch, queue));
            return result;
        });
        int failedClaims = 0;
        int processed = 0;
        for (String id : ids) {
            if (!acceptingClaims.getAsBoolean() || Thread.currentThread().isInterrupted()) break;
            LedgerEntry claimed;
            try { claimed = claim(id); }
            catch (RuntimeException failure) {
                failedClaims++;
                continue;
            }
            if (claimed == null) continue;
            processed++;
            execute(queue, claimed);
        }
        if (failedClaims > 0) log.warn("[SecurityLedger] deferred {} failed claims in {}", failedClaims, queue);
        return processed;
    }
    private void execute(LedgerOutboxQueue queue, LedgerEntry claimed) {
        try {
            if (claimed.payload().startsWith(LedgerMutationFences.TASK_PREFIX)) {
                var result = mutations.fetch(claimed.payload());
                finish(claimed, result.terminal() ? null : Instant.now().plusSeconds(RETRY_SECONDS), result);
            } else {
                finish(claimed, claimed.id().startsWith(LedgerPasswordGrace.PREFIX)
                        ? authorizations.deliverGrace(claimed.payload()) : converge(claimed.payload()), null);
            }
        }
        catch (RuntimeException exception) {
            try { finish(claimed, Instant.now().plusSeconds(queue == LedgerOutboxQueue.AUDIT ? AUDIT_RETRY_SECONDS : RETRY_SECONDS), null); }
            catch (RuntimeException unavailable) { /* 已持久租约到期后由另一节点接管。 */ }
            log.warn("[SecurityLedger] reconciliation retained for retry");
        }
    }

    private LedgerEntry claim(String id) {
        return ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.OUTBOX, id, true).orElse(null);
            return row == null ? null : claimLocked(tx, row, tx.now());
        });
    }

    static LedgerEntry claimLocked(JdbcSecurityLedger tx, LedgerEntry row, Instant now) {
        if (!due(row, now)) return null;
        var fields = fields(row);
        fields.put(LedgerField.STATUS, LedgerOutboxStatus.RUNNING.getValue());
        fields.put(LedgerField.LEASE_FENCE, Long.toString(Math.addExact(Long.parseLong(fields.get(LedgerField.LEASE_FENCE)), 1)));
        fields.put(LedgerField.ATTEMPTS, Long.toString(Math.addExact(Long.parseLong(fields.get(LedgerField.ATTEMPTS)), 1)));
        fields.put(LedgerField.LEASE_UNTIL, now.plusSeconds(LEASE_SECONDS).toString());
        var next = new LedgerEntry(row.id(), Math.incrementExact(row.version()), row.expiresAt(), LedgerPasswordGrace.claim(row, now), fields);
        return tx.compareAndSet(LedgerTable.OUTBOX, row.version(), next) ? next : null;
    }
    private Instant converge(String sid) {
        if (sid.startsWith(LedgerProjections.OUTBOX_PREFIX)) { projections.deliver(sid); return null; }
        if (sid.startsWith(LedgerAuditOutbox.TASK_PREFIX)) { audit.deliver(sid); return null; }
        var row = ledger.transaction(tx -> tx.read(LedgerTable.SESSION, sid, false).orElse(null));
        if (row == null) return null;
        var state = LedgerLifecycle.getEnum(row.fields().get(LedgerField.STATUS));
        if (state == LedgerLifecycle.RETIRED || state == LedgerLifecycle.REVOKED || state == LedgerLifecycle.EXPIRED) return null;
        var authorization = codec.decode(row.payload()).authorization();
        String operationId = authorization.getAttribute(LedgerAuthorizations.OPERATION);
        if (state == LedgerLifecycle.PENDING && operationId != null) {
            var operation = ledger.transaction(tx -> tx.read(LedgerTable.OPERATION, operationId, false).orElse(null));
            if (operation == null || terminal(operation)) {
                authorizations.revokeObserved(sid, row.version());
                return null;
            }
            if (!operation.expiresAt().isAfter(Instant.now())) {
                return ledger.transaction(tx -> {
                    if (operation.expiresAt().isAfter(tx.now())) return operation.expiresAt();
                    bff.expireCandidate(tx, row, operation);
                    return null;
                });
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
                return ledger.transaction(tx -> {
                    if (delivery.getRecoveryExpiresAt().isAfter(tx.now())) return delivery.getRecoveryExpiresAt();
                    authorizations.expireUndelivered(tx, row);
                    var current = tx.read(LedgerTable.SESSION, sid, false).orElse(null);
                    if (current == null || !LedgerLifecycle.ACTIVE.getValue().equals(current.fields().get(LedgerField.STATUS))) return null;
                    return current.version() == row.version() ? current.expiresAt() : tx.now().plusSeconds(RETRY_SECONDS);
                });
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
    private void finish(LedgerEntry claimed, Instant nextAt, SecurityMutationResult result) {
        ledger.transaction(tx -> {
            var current = tx.read(LedgerTable.OUTBOX, claimed.id(), true).orElse(null);
            if (current == null || current.version() != claimed.version()
                    || !current.fields().get(LedgerField.LEASE_FENCE).equals(claimed.fields().get(LedgerField.LEASE_FENCE))) return null;
            var fields = fields(current); fields.put(LedgerField.STATUS, (nextAt == null ? LedgerOutboxStatus.DONE : LedgerOutboxStatus.PENDING).getValue());
            Instant now = tx.now();
            if (result != null && !Instant.parse(current.fields().get(LedgerField.LEASE_UNTIL)).isAfter(now)) return null;
            fields.remove(LedgerField.LEASE_UNTIL);
            fields.put(LedgerField.AVAILABLE_AT, (nextAt == null ? now : nextAt).toString());
            String payload = nextAt == null && result == null && retention.isProofWritesEnabled()
                    ? LedgerDelivery.completed(current, now) : current.payload();
            var next = new LedgerEntry(current.id(), current.version() + 1, current.expiresAt(), payload, fields);
            if (!tx.compareAndSet(LedgerTable.OUTBOX, current.version(), next)) throw new IllegalStateException("Lost task lease");
            if (nextAt == null && result != null) mutations.completed(tx, next, result, now);
            return null;
        });
    }
    private static boolean due(LedgerEntry row, Instant now) {
        return LedgerOutboxStatus.RUNNING.getValue().equals(row.fields().get(LedgerField.STATUS))
                ? !Instant.parse(row.fields().get(LedgerField.LEASE_UNTIL)).isAfter(now)
                : LedgerOutboxStatus.PENDING.getValue().equals(row.fields().get(LedgerField.STATUS)) && !Instant.parse(row.fields().get(LedgerField.AVAILABLE_AT)).isAfter(now);
    }
    private boolean terminal(LedgerEntry row) {
        String state = row.fields().get(LedgerField.STATUS);
        return com.ingot.framework.commons.model.bff.BffLoginStage.FAILED.getValue().equals(state)
                || com.ingot.framework.commons.model.bff.BffLoginStage.EXPIRED.getValue().equals(state);
    }
    private static EnumMap<LedgerField, String> fields(LedgerEntry row) { var result = new EnumMap<LedgerField, String>(LedgerField.class); result.putAll(row.fields()); return result; }
}
