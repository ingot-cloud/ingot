package com.ingot.cloud.auth.ledger;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ingot.framework.commons.model.security.SecurityMutationConfirmation;
import org.springframework.dao.DataAccessResourceFailureException;

/**
 * <p>原操作密文内的版本化证明。未收到持久回执前始终没有物理截止。</p>
 *
 * @author jy
 * @since 1.0.0
 */
record LedgerMutationProof(SecurityMutationConfirmation confirmation, SecurityMutationConfirmation.Receipt receipt,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
                           int extraDays) {
    LedgerMutationProof(SecurityMutationConfirmation confirmation, SecurityMutationConfirmation.Receipt receipt) {
        this(confirmation, receipt, 0);
    }

    // READY 在领取事务中提高声明，ACKED 不重写对端承诺，也不从扫描时刻重新计时。
    LedgerMutationProof extend(int days) {
        var c = confirmation;
        if (days <= c.days() + extraDays) return this;
        if (receipt != null) return new LedgerMutationProof(c, receipt, days - c.days());
        return new LedgerMutationProof(new SecurityMutationConfirmation(c.request(), c.fence(), c.status(),
                c.incarnation(), c.completedAt(), days), null);
    }

    Instant cutoff() {
        return receipt == null ? null : receipt.retainUntil().plus(Duration.ofDays(extraDays));
    }

    private static final String READY = "mutation-v1:READY:";
    private static final String ACKED = "mutation-v1:ACKED:";
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    static boolean present(LedgerEntry row) {
        return row.payload().startsWith(READY) || row.payload().startsWith(ACKED);
    }

    static LedgerMutationProof read(LedgerEntry row) {
        boolean ready = row.payload().startsWith(READY);
        if (!present(row)) throw invalid();
        try {
            var value = JSON.readValue(row.payload().substring(READY.length()), LedgerMutationProof.class);
            var proof = value.confirmation;
            if (value.extraDays < 0 || (ready && value.extraDays != 0)
                    || ready != (value.receipt == null) || ready != (row.expiresAt() == null)
                    || ready != row.fields().containsKey(LedgerField.LEASE_UNTIL)
                    || !proof.request().requestDigest().equals(row.fields().get(LedgerField.REQUEST_DIGEST))
                    || !proof.status().getValue().equals(row.fields().get(LedgerField.STATUS))
                    || !new com.ingot.framework.commons.model.security.SecurityMutationResult(
                            proof.request(), proof.status(), proof.fence()).terminal()
                    || proof.completedAt() == null || proof.days() < 90 || proof.fence() <= 0) throw invalid();
            if (!ready) {
                proof.verify(value.receipt);
                if (!value.cutoff().equals(row.expiresAt())) throw invalid();
            }
            return value;
        } catch (java.io.IOException failure) { throw invalid(); }
    }

    static LedgerEntry save(JdbcSecurityLedger tx, LedgerEntry previous, Map<LedgerField, String> fields, LedgerMutationProof proof) {
        try {
            boolean ready = proof.receipt == null;
            var row = new LedgerEntry(previous.id(), previous.version() + 1,
                    proof.cutoff(),
                    (ready ? READY : ACKED) + JSON.writeValueAsString(proof), fields);
            if (!proof.equals(read(row)) || !tx.compareAndSet(LedgerTable.OPERATION, previous.version(), row)) throw invalid();
            return row;
        } catch (java.io.IOException failure) { throw invalid(); }
    }

    private static DataAccessResourceFailureException invalid() {
        return new DataAccessResourceFailureException("Invalid mutation retention proof");
    }

    @Override public String toString() { return "LedgerMutationProof[redacted]"; }
}
