package com.ingot.cloud.auth.ledger;

import java.time.Instant;

import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties.Kind;

/**
 * <p>仅在投递成功后与 DONE 同事务写入的密文凭证。保留原消息以核对固定事件和关联。</p>
 *
 * @author jy
 * @since 1.0.0
 */
record LedgerDelivery(Kind kind, Instant doneAt, String original) {
    private static final String PREFIX = "delivery-v1:";
    private static final LedgerBffCodec CODEC = new LedgerBffCodec();

    static String completed(LedgerEntry task, Instant at) {
        Kind kind = classify(task, task.payload());
        if (kind == null) return task.payload();
        return PREFIX + CODEC.encode(new LedgerDelivery(kind, at, task.payload()));
    }

    static LedgerDelivery verified(LedgerEntry task) {
        var fields = task.fields();
        if (!LedgerOutboxStatus.DONE.getValue().equals(fields.get(LedgerField.STATUS))
                || fields.containsKey(LedgerField.LEASE_UNTIL) || !task.payload().startsWith(PREFIX)
                || Long.parseLong(fields.getOrDefault(LedgerField.ATTEMPTS, "0")) < 1
                || Long.parseLong(fields.getOrDefault(LedgerField.LEASE_FENCE, "0")) < 1) return null;
        var proof = CODEC.decode(task.payload().substring(PREFIX.length()), LedgerDelivery.class);
        if (proof.kind == null || proof.kind != classify(task, proof.original)
                || !proof.doneAt.equals(Instant.parse(fields.get(LedgerField.AVAILABLE_AT)))) {
            throw new IllegalStateException("Inconsistent task completion");
        }
        return proof;
    }

    private static Kind classify(LedgerEntry task, String payload) {
        String root = task.fields().get(LedgerField.ROOT_ID);
        String op = task.fields().get(LedgerField.OPERATION_ID);
        if (task.id().startsWith(LedgerProjections.OUTBOX_PREFIX)) {
            return root != null && op == null && payload.startsWith(LedgerProjections.OUTBOX_PREFIX)
                    && payload.length() > LedgerProjections.OUTBOX_PREFIX.length() ? Kind.PROJECTION : null;
        }
        if (task.id().startsWith(LedgerPasswordGrace.PREFIX)) {
            return op != null && LedgerPasswordGrace.confirmed(task.id(), payload) ? Kind.SECURITY : null;
        }
        if (op != null) return null;
        if (payload.startsWith(LedgerAuditOutbox.TASK_PREFIX)) {
            var event = LedgerAuditOutbox.decode(payload);
            return root == null && task.id().equals(event.getEventId()) ? Kind.AUDIT : null;
        }
        return root != null && !payload.isBlank() && !payload.contains(":") ? Kind.SECURITY : null;
    }

    @Override public String toString() { return "LedgerDelivery[redacted]"; }
}
