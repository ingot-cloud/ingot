package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

import com.ingot.framework.commons.model.bff.BffLoginStage;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties.Kind;

/**
 * <p>锁内沿索引双向核实整条引用链。待办先回收，互相引用的身份行同批提交。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class LedgerRetentionGroup {
    /** 表内唯一键，仅用于本轮内存去重。 */
    record Key(LedgerTable table, String id) {}
    /** 同一索引方向的多个条件可合并。field 为空时按主键读取。 */
    private record Index(LedgerTable table, LedgerField field) {}
    /** 业务保护或预算耗尽不改变安全账本状态。 */
    static final class Protected extends RuntimeException {
        Protected(String reason) { super(reason, null, false, false); }
    }

    private static final LedgerContextCodec CONTEXTS = new LedgerContextCodec();
    private static final LedgerOperationCodec OPERATIONS = new LedgerOperationCodec();
    private static final int PAGE_SIZE = 100;
    private final JdbcSecurityLedger tx;
    private final BooleanSupplier expired;
    private final Map<Index, Set<String>> requests = new LinkedHashMap<>();
    private final Map<Key, Set<Key>> incoming = new HashMap<>();
    private final List<Runnable> checks = new ArrayList<>();
    private Key source;
    private final Instant now;
    private final Map<Key, LedgerEntry> rows = new LinkedHashMap<>();
    private final ArrayDeque<Key> pending = new ArrayDeque<>();
    private Instant latest = Instant.MIN;
    private boolean delivery;

    LedgerRetentionGroup(JdbcSecurityLedger tx, Instant now, BooleanSupplier expired) {
        this.tx = tx;
        this.expired = expired;
        this.now = now;
    }

    Instant inspect(LedgerTable table, LedgerEntry entry, LedgerDelivery proof) {
        delivery = proof != null;
        if (delivery) {
            String root = entry.fields().get(LedgerField.ROOT_ID);
            String operation = entry.fields().get(LedgerField.OPERATION_ID);
            link(LedgerTable.CONTEXT, root);
            if (operation != null) {
                if (!entry.id().equals(LedgerPasswordGrace.PREFIX + tx.digest("grace-operation", operation))) protect("unknown");
                if (root == null || tx.read(LedgerTable.OPERATION, operation, true).isPresent())
                    link(LedgerTable.OPERATION, operation);
            } else if (proof.kind() != Kind.AUDIT) {
                link(LedgerTable.SESSION, sessionId(proof));
            }
        } else add(table, entry);

        // 逐层合并索引查找。任何一页未读完都不允许按已发现的子集删除。
        while (!pending.isEmpty() || !requests.isEmpty()) {
            while (!pending.isEmpty()) {
                checkBudget();
                source = pending.remove();
                visit(source.table(), rows.get(source));
            }
            // 先验证本层直接引用的归属，避免后续未投递记录掩盖凭据错链。
            requests.forEach((index, ids) -> { if (index.field() == null) load(index, ids); });
            for (var check : checks) {
                checkBudget();
                check.run();
            }
            checks.clear();
            requests.forEach((index, ids) -> { if (index.field() != null) load(index, ids); });
            requests.clear();
        }
        return delivery ? verifyDelivery(entry, proof) : latest;
    }

    private String sessionId(LedgerDelivery proof) {
        return proof.kind() == Kind.PROJECTION
                ? proof.original().substring(LedgerProjections.OUTBOX_PREFIX.length()) : proof.original();
    }

    /** 只复用本事务已锁定的身份关系。任务归属、完成时间和投递证明逐条检查。 */
    Instant verifyDelivery(LedgerEntry entry, LedgerDelivery proof) {
        String op = entry.fields().get(LedgerField.OPERATION_ID);
        if (op != null) {
            if (!rows.containsKey(new Key(LedgerTable.OPERATION, op))
                    && rows.keySet().stream().noneMatch(key -> key.table() == LedgerTable.SESSION
                    && op.equals(tx.digest("grace-authorization", key.id())))) protect("missing");
        } else if (proof.kind() != Kind.AUDIT) {
            verifySession(sessionId(proof), entry.fields().get(LedgerField.ROOT_ID));
        }
        if (!proof.doneAt().isBefore(now)) protect("active");
        return proof.doneAt().isAfter(latest) ? proof.doneAt() : latest;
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
                    checks.add(() -> {
                        var access = rows.get(new Key(LedgerTable.TOKEN, ref.accessDigest()));
                        if (!ref.ownsAccess(access, fields.get(LedgerField.RESULT_SID))) protect("missing");
                        var cookie = rows.get(new Key(LedgerTable.TOKEN, ref.cookieDigest()));
                        var value = LedgerBffPayloads.cookie(cookie);
                        if (value == null || !value.bindingDigest().equals(fields.get(LedgerField.BINDING_DIGEST))) protect("missing");
                        ref.verify(row, value.view(cookie, null));
                    });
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
            if (kind == LedgerTokenKind.BFF_COOKIE) checks.add(() -> {
                var op = rows.get(new Key(LedgerTable.OPERATION, family));
                var completion = OPERATIONS.decode(op.payload()).getCompletion();
                if (completion == null) {
                    if (LedgerBffPayloads.cookie(row) != null || !idMatchesLegacyCookie(row, family)) protect("unknown");
                } else if (!row.id().equals(completion.reference().cookieDigest())) protect("missing");
            });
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
        checks.add(() -> verifySession(sid, root));
    }

    private void verifySession(String sid, String root) {
        var session = rows.get(new Key(LedgerTable.SESSION, sid));
        if (session == null || root == null || !root.equals(session.fields().get(LedgerField.ROOT_ID))) protect("missing");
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
        if (id == null) return;
        Key target = new Key(table, id);
        if (!delivery && source != null) incoming.computeIfAbsent(target, ignored -> new LinkedHashSet<>()).add(source);
        if (!rows.containsKey(target)) request(table, null, id);
    }

    private void reverse(LedgerTable table, LedgerField field, String id) {
        request(table, field, id);
    }

    private void request(LedgerTable table, LedgerField field, String id) {
        requests.computeIfAbsent(new Index(table, field), ignored -> new LinkedHashSet<>()).add(id);
    }

    private void load(Index index, Set<String> values) {
        var table = index.table();
        var ids = values.stream().filter(id -> index.field() != null || !rows.containsKey(new Key(table, id))).sorted().toList();
        for (int i = 0; i < ids.size(); i += PAGE_SIZE) {
            var keys = ids.subList(i, Math.min(i + PAGE_SIZE, ids.size()));
            String after = null;
            while (true) {
                checkBudget();
                var page = tx.retentionLinks(table, index.field(), keys, after, PAGE_SIZE);
                if (index.field() == null && page.size() != keys.size()) protect("missing");
                for (var child : page) {
                    if (table != LedgerTable.OUTBOX) add(table, child);
                    else if (!delivery || LedgerDelivery.verified(child) == null) protect("outstanding");
                }
                if (index.field() == null || page.size() < PAGE_SIZE) break;
                after = page.getLast().id();
            }
        }
    }

    private void add(LedgerTable table, LedgerEntry row) {
        Key key = new Key(table, row.id());
        if (rows.putIfAbsent(key, row) == null) pending.add(key);
    }

    /** 删除一行时必须带走所有仍引用它的行。按入边闭包选取，互引的行永不跨批。 */
    Map<Key, LedgerEntry> slice(int limit) {
        if (rows.size() <= limit) return rows;
        var result = new LinkedHashMap<Key, LedgerEntry>();
        for (var key : rows.keySet()) {
            if (result.size() == limit) break;
            if (result.containsKey(key)) continue;
            checkBudget();
            var unit = new LinkedHashSet<Key>();
            var queue = new ArrayDeque<Key>();
            queue.add(key);
            while (!queue.isEmpty() && unit.size() + result.size() <= limit) {
                var next = queue.remove();
                if (!result.containsKey(next) && unit.add(next))
                    queue.addAll(incoming.getOrDefault(next, Set.of()));
            }
            if (unit.size() + result.size() <= limit) unit.forEach(k -> result.put(k, rows.get(k)));
        }
        return result;
    }

    private void checkBudget() {
        if (expired.getAsBoolean()) protect("scan_deferred");
    }

    private static void protect(String reason) { throw new Protected(reason); }
}
