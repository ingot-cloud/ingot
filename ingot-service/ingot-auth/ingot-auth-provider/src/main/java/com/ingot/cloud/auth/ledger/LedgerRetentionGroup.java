package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.ingot.framework.commons.model.bff.BffLoginStage;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties.Kind;

/**
 * <p>锁内沿索引双向核实整条引用链。待办先回收，互相引用的身份行同批提交。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class LedgerRetentionGroup {
    record Key(LedgerTable table, String id) {}
    static final class Protected extends RuntimeException {
        Protected(String reason) { super(reason, null, false, false); }
    }

    private static final LedgerContextCodec CONTEXTS = new LedgerContextCodec();
    private static final LedgerOperationCodec OPERATIONS = new LedgerOperationCodec();
    private final JdbcSecurityLedger tx;
    private final int limit;
    private final Instant now;
    private final Map<Key, LedgerEntry> rows = new LinkedHashMap<>();
    private final ArrayDeque<Key> pending = new ArrayDeque<>();
    private Instant latest = Instant.MIN;
    private boolean delivery;

    LedgerRetentionGroup(JdbcSecurityLedger tx, int limit, Instant now) {
        this.tx = tx;
        this.limit = limit;
        this.now = now;
    }

    Instant inspect(LedgerTable table, LedgerEntry entry, LedgerDelivery proof) {
        delivery = proof != null;
        if (delivery) {
            later(proof.doneAt());
            String root = entry.fields().get(LedgerField.ROOT_ID);
            String operation = entry.fields().get(LedgerField.OPERATION_ID);
            link(LedgerTable.CONTEXT, root);
            if (operation != null) {
                if (!entry.id().equals(LedgerPasswordGrace.PREFIX + tx.digest("grace-operation", operation))) protect("unknown");
                if (root == null || tx.read(LedgerTable.OPERATION, operation, true).isPresent()) {
                    link(LedgerTable.OPERATION, operation);
                }
            } else if (proof.kind() != Kind.AUDIT) {
                String sid = proof.kind() == Kind.PROJECTION
                        ? proof.original().substring(LedgerProjections.OUTBOX_PREFIX.length()) : proof.original();
                link(LedgerTable.SESSION, sid);
                if (!Objects.equals(root, rows.get(new Key(LedgerTable.SESSION, sid)).fields().get(LedgerField.ROOT_ID))) protect("missing");
            }
        } else add(table, entry);
        while (!pending.isEmpty()) {
            Key key = pending.remove();
            visit(key.table(), rows.get(key));
        }
        if (delivery) {
            String op = entry.fields().get(LedgerField.OPERATION_ID);
            if (op != null && !rows.containsKey(new Key(LedgerTable.OPERATION, op))
                    && rows.keySet().stream().noneMatch(key -> key.table() == LedgerTable.SESSION
                    && op.equals(tx.digest("grace-authorization", key.id())))) protect("missing");
        }
        return latest;
    }

    Map<Key, LedgerEntry> rows() { return rows; }

    private void visit(LedgerTable table, LedgerEntry row) {
        if (row.expiresAt() == null) protect("no_deadline");
        later(row.expiresAt());
        var fields = row.fields();
        for (var clock : List.of(LedgerField.ABSOLUTE_EXPIRES_AT, LedgerField.RECOVERY_EXPIRES_AT,
                LedgerField.DELIVERED_AT, LedgerField.LEASE_UNTIL)) {
            if (!fields.containsKey(clock)) continue;
            Instant time = Instant.parse(fields.get(clock));
            if (clock == LedgerField.RECOVERY_EXPIRES_AT && !time.isBefore(now)) protect("recovery");
            if (clock == LedgerField.LEASE_UNTIL && !time.isBefore(now)) protect("leased");
            later(time);
        }
        String root = fields.get(LedgerField.ROOT_ID);
        String status = fields.get(LedgerField.STATUS);
        String id = row.id();
        if (table == LedgerTable.CONTEXT || table == LedgerTable.SESSION) {
            if (status == null || LedgerLifecycle.PENDING.getValue().equals(status)) protect("pending");
            if (!List.of("ACTIVE", "RETIRED", "REVOKED", "EXPIRED").contains(status)) protect("unknown");
        }
        switch (table) {
            case TOKEN -> token(row, root, status);
            case SESSION -> {
                if (root == null) protect("missing");
                link(LedgerTable.CONTEXT, root);
                reverse(LedgerTable.TOKEN, LedgerField.SID, id);
                reverse(LedgerTable.TOKEN, LedgerField.FAMILY_ID, id);
                reverse(LedgerTable.OPERATION, LedgerField.RESULT_SID, id);
            }
            case CONTEXT -> {
                if (fields.containsKey(LedgerField.APP_ID)) {
                    var context = CONTEXTS.decode(row.payload());
                    if (context.getRecoveryExpiresAt() != null && !context.getRecoveryExpiresAt().isBefore(now))
                        protect("recovery");
                    later(context.getRecoveryExpiresAt());
                    later(context.getDeliveredAt());
                    link(LedgerTable.BINDING, context.getBindingDigest());
                    link(LedgerTable.OPERATION, context.getOperationId());
                }
                linkSession(fields.get(LedgerField.CURRENT_SID), id);
                reverse(LedgerTable.BINDING, LedgerField.CURRENT_CONTEXT, id);
                for (var child : List.of(LedgerTable.SESSION, LedgerTable.TOKEN, LedgerTable.OPERATION, LedgerTable.OUTBOX))
                    reverse(child, LedgerField.ROOT_ID, id);
            }
            case OPERATION -> {
                if (status == null || !List.of(BffLoginStage.COMPLETED.getValue(), BffLoginStage.FAILED.getValue(),
                        BffLoginStage.EXPIRED.getValue()).contains(status)) protect("unresolved");
                link(LedgerTable.CONTEXT, root);
                var data = OPERATIONS.decode(row.payload());
                link(LedgerTable.CONTEXT, data.getSourceRootId());
                if (data.getCompletion() != null) {
                    if (!data.getCompletion().erased()) protect("recovery");
                    var ref = data.getCompletion().reference();
                    link(LedgerTable.TOKEN, ref.cookieDigest());
                    link(LedgerTable.TOKEN, ref.accessDigest());
                    var access = rows.get(new Key(LedgerTable.TOKEN, ref.accessDigest()));
                    if (!ref.ownsAccess(access, fields.get(LedgerField.RESULT_SID))) protect("missing");
                    var cookie = rows.get(new Key(LedgerTable.TOKEN, ref.cookieDigest()));
                    var value = LedgerBffPayloads.cookie(cookie);
                    if (value == null || !value.bindingDigest().equals(fields.get(LedgerField.BINDING_DIGEST))) protect("missing");
                    ref.verify(row, value.view(cookie, null));
                }
                link(LedgerTable.BINDING, fields.get(LedgerField.BINDING_DIGEST));
                link(LedgerTable.SESSION, fields.get(LedgerField.RESULT_SID));
                reverse(LedgerTable.TOKEN, LedgerField.FAMILY_ID, id);
                reverse(LedgerTable.OUTBOX, LedgerField.OPERATION_ID, id);
            }
            case BINDING -> {
                if (!fields.containsKey(LedgerField.SLOT_EPOCH) || !fields.containsKey(LedgerField.APP_ID)) protect("unknown");
                link(LedgerTable.CONTEXT, fields.get(LedgerField.CURRENT_CONTEXT));
                reverse(LedgerTable.OPERATION, LedgerField.BINDING_DIGEST, id);
            }
            default -> protect("unknown");
        }
    }

    private void token(LedgerEntry row, String root, String status) {
        var fields = row.fields();
        String family = fields.get(LedgerField.FAMILY_ID);
        String sid = fields.get(LedgerField.SID);
        LedgerTokenKind kind;
        try {
            kind = LedgerTokenKind.getEnum(fields.get(LedgerField.TOKEN_TYPE));
            if (kind == null || status == null) protect("unknown");
            if (LedgerCredentialStatus.getEnum(status) == LedgerCredentialStatus.PENDING && kind != LedgerTokenKind.BFF_STATE)
                protect("pending");
        } catch (IllegalArgumentException | NullPointerException invalid) { throw new Protected("unknown"); }
        if (kind == LedgerTokenKind.BFF_STATE || kind == LedgerTokenKind.BFF_COOKIE) {
            if (family == null) protect("missing");
            link(LedgerTable.OPERATION, family);
            if (kind == LedgerTokenKind.BFF_COOKIE) {
                var op = rows.get(new Key(LedgerTable.OPERATION, family));
                var completion = OPERATIONS.decode(op.payload()).getCompletion();
                if (completion == null) {
                    if (LedgerBffPayloads.cookie(row) != null || !idMatchesLegacyCookie(row, family)) protect("unknown");
                } else if (!row.id().equals(completion.reference().cookieDigest())) protect("missing");
            }
        } else if (family != null) {
            if (!family.equals(sid)) protect("missing");
        }
        if (kind != LedgerTokenKind.PREAUTH_SESSION && kind != LedgerTokenKind.BFF_STATE && (root == null || sid == null))
            protect("missing");
        link(LedgerTable.CONTEXT, root);
        linkSession(sid, root);
    }

    private void linkSession(String sid, String root) {
        if (sid == null) return;
        link(LedgerTable.SESSION, sid);
        if (root == null || !root.equals(rows.get(new Key(LedgerTable.SESSION, sid)).fields().get(LedgerField.ROOT_ID)))
            protect("missing");
    }

    private boolean idMatchesLegacyCookie(LedgerEntry row, String family) {
        var value = new LedgerBffCodec().decode(row.payload(), com.ingot.framework.commons.model.bff.BffSession.class);
        return family.equals(value.getTransactionId()) && row.id().equals(tx.digest("bff-cookie:" + value.getAppId(), value.getSessionId()));
    }

    private void later(Instant time) {
        if (time != null && time.isAfter(latest)) latest = time;
        if (!latest.isBefore(now)) protect("active");
    }
    private void link(LedgerTable table, String id) {
        if (id == null || rows.containsKey(new Key(table, id))) return;
        add(table, tx.read(table, id, true).orElseThrow(() -> new Protected("missing")));
    }
    private void reverse(LedgerTable table, LedgerField field, String id) {
        var children = tx.find(table, Map.of(field, id), limit + 1, true);
        if (children.size() > limit) protect("oversize");
        for (var child : children) {
            if (table != LedgerTable.OUTBOX) add(table, child);
            else if (!delivery || LedgerDelivery.verified(child) == null) protect("outstanding");
        }
    }
    private void add(LedgerTable table, LedgerEntry row) {
        Key key = new Key(table, row.id());
        if (rows.putIfAbsent(key, row) == null) pending.add(key);
        if (rows.size() > limit) protect("oversize");
    }
    private static void protect(String reason) { throw new Protected(reason); }
}
