package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import java.util.Map;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ingot.cloud.auth.ledger.JwtKeyOperations.Operation;

/**
 * <p>在当前签名账本事务内保存加密工单及操作审计，不向页面投影身份和原因。</p>
 * @author jy
 * @since 1.0.0
 */
final class JwtKeyJournal {
    static final String PREFIX = "jwt-key:";
    static final String PENDING = "PENDING", REPLACING = "REPLACING", APPLIED = "APPLIED";
    private static final String STATUS_PREFIX = "JWK_";
    static final String REPLACING_STATUS = STATUS_PREFIX + REPLACING;
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private JwtKeyJournal() {}

    /** 只写入账本加密载荷，保留原始身份、目标角色和完成时间。 */
    record Audit(String account, String member, String address, String reason, boolean wasSigning,
                 Operation operation, Instant finishedAt) {
        @Override public String toString() { return "JwtKeyAudit[redacted]"; }
    }

    static String binding(JdbcSecurityLedger tx) {
        return tx.digest("jwt-management", "operations");
    }

    private static Map<LedgerField, String> fields(JdbcSecurityLedger tx, String status) {
        return Map.of(LedgerField.BINDING_DIGEST, binding(tx), LedgerField.STATUS, STATUS_PREFIX + status);
    }

    static boolean insert(JdbcSecurityLedger tx, Audit audit) {
        var op = audit.operation();
        return tx.insert(LedgerTable.OPERATION, new LedgerEntry(PREFIX + op.requestId(), 0, op.expiresAt(),
                encode(audit), fields(tx, op.status())));
    }

    // 只在控制行已锁定且先前无签名密钥时查询，正常签发不增加读取。
    static void completeReplacement(JdbcSecurityLedger tx, String target) {
        for (var entry : tx.find(LedgerTable.OPERATION, fields(tx, REPLACING), 1, true)) {
            var pending = audit(entry);
            var op = pending.operation();
            if (op.mode() != JwtKeyMode.DIRECT || !pending.wasSigning() || !REPLACING.equals(op.status())
                    || !JwtKeyOperations.REVOKE.equals(op.action())) throw new IllegalStateException("JWT operation conflict");
            finish(tx, entry, pending, change(op, APPLIED, target));
        }
    }

    static void finish(JdbcSecurityLedger tx, LedgerEntry entry, Audit pending, Operation result) {
        var audit = new Audit(pending.account(), pending.member(), pending.address(), pending.reason(),
                pending.wasSigning(), result, tx.now());
        if (!tx.compareAndSet(LedgerTable.OPERATION, entry.version(), new LedgerEntry(entry.id(),
                entry.version() + 1, entry.expiresAt(), encode(audit), fields(tx, result.status()))))
            throw new IllegalStateException("JWT key operation conflict");
    }

    static Operation change(Operation op, String status, String target) {
        return new Operation(op.requestId(), op.action(), op.kid(), target, status, op.requestedAt(), op.expiresAt(), op.mode());
    }

    static Audit audit(LedgerEntry row) {
        try { return JSON.readValue(row.payload(), Audit.class); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("JWT operation unavailable"); }
    }

    private static String encode(Audit audit) {
        try { return JSON.writeValueAsString(audit); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("JWT operation unavailable"); }
    }

}
