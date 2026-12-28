package com.ingot.cloud.auth.ledger;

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
record LedgerMutationProof(SecurityMutationConfirmation confirmation, SecurityMutationConfirmation.Receipt receipt) {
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
            if (ready != (value.receipt == null) || ready != (row.expiresAt() == null)
                    || ready != row.fields().containsKey(LedgerField.LEASE_UNTIL)
                    || !proof.request().requestDigest().equals(row.fields().get(LedgerField.REQUEST_DIGEST))
                    || !proof.status().getValue().equals(row.fields().get(LedgerField.STATUS))
                    || !new com.ingot.framework.commons.model.security.SecurityMutationResult(
                            proof.request(), proof.status(), proof.fence()).terminal()
                    || proof.completedAt() == null || proof.days() < 90 || proof.fence() <= 0) throw invalid();
            if (!ready) {
                proof.verify(value.receipt);
                if (!value.receipt.retainUntil().equals(row.expiresAt())) throw invalid();
            }
            return value;
        } catch (java.io.IOException failure) { throw invalid(); }
    }

    static void save(JdbcSecurityLedger tx, LedgerEntry previous, Map<LedgerField, String> fields, LedgerMutationProof proof) {
        try {
            boolean ready = proof.receipt == null;
            var row = new LedgerEntry(previous.id(), previous.version() + 1,
                    ready ? null : proof.receipt.retainUntil(),
                    (ready ? READY : ACKED) + JSON.writeValueAsString(proof), fields);
            if (!proof.equals(read(row)) || !tx.compareAndSet(LedgerTable.OPERATION, previous.version(), row)) throw invalid();
        } catch (java.io.IOException failure) { throw invalid(); }
    }

    private static DataAccessResourceFailureException invalid() {
        return new DataAccessResourceFailureException("Invalid mutation retention proof");
    }

    @Override public String toString() { return "LedgerMutationProof[redacted]"; }
}
