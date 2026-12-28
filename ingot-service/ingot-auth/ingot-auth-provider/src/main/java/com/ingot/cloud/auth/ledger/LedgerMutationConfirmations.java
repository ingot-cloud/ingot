package com.ingot.cloud.auth.ledger;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import com.ingot.framework.commons.model.security.SecurityMutationConfirmation;
import com.ingot.framework.commons.model.security.SecurityMutationStatus;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties;
import io.micrometer.core.instrument.Metrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * <p>独立于撤销通道的就绪确认。先提交领取版本，再在锁外请求 IAM，最后校验租约和版本。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@RequiredArgsConstructor
public final class LedgerMutationConfirmations {
    private static final List<SecurityMutationStatus> STATES =
            List.of(SecurityMutationStatus.COMMITTED, SecurityMutationStatus.ROLLED_BACK);
    private final JdbcSecurityLedger ledger;
    private final LedgerMutationFences mutations;
    private final Function<SecurityMutationConfirmation, SecurityMutationConfirmation.Receipt> send;
    private final SecurityRetentionProperties settings;
    private final Map<SecurityMutationStatus, String> history = new EnumMap<>(SecurityMutationStatus.class);
    private int turn;
    private int historyTurn;

    /** 不因物理清理暂停而停止回执。每轮最多处理一批，旧记录只单向补扫一遍。 */
    @Scheduled(fixedDelay = 5000, scheduler = LedgerRetention.SCHEDULER)
    public synchronized void reconcile() {
        if (!settings.isConfirmationEnabled() || !settings.isProofWritesEnabled()) return;
        long stop = System.nanoTime() + Duration.ofMillis(settings.getBudgetMillis()).toNanos();
        try {
            if (settings.isBackfillEnabled()) backfill(STATES.get(Math.floorMod(historyTurn++, STATES.size())));
            for (int i = 0; i < settings.getBatchSize() && System.nanoTime() < stop; i++) {
                LedgerEntry claimed = claim();
                if (claimed == null) return;
                try {
                    var proof = LedgerMutationProof.read(claimed).confirmation();
                    acknowledge(claimed, send.apply(proof));
                } catch (RuntimeException unavailable) {
                    settings.halt();
                    Metrics.counter("ingot.security.retention.confirm.failure").increment();
                    var proof = LedgerMutationProof.read(claimed).confirmation();
                    Instant leased = Instant.parse(claimed.fields().get(LedgerField.LEASE_UNTIL));
                    if (leased.minusSeconds(60).isAfter(proof.floor(settings.getMutationDays()))) {
                        Metrics.counter("ingot.security.retention.confirm.overdue").increment();
                        log.error("跨库回执已超过保护期，保留 READY 并转人工核查");
                    } else log.warn("跨库回执未确认，保留 READY 并按原声明重试");
                }
            }
        } catch (RuntimeException unavailable) {
            settings.halt();
            log.error("跨库确认状态异常，暂停物理回收");
        }
    }

    LedgerEntry claim() {
        return ledger.transaction(tx -> {
            for (int i = 0; i < STATES.size(); i++) {
                var state = STATES.get(Math.floorMod(turn++, STATES.size()));
                var rows = tx.confirmationPage(state.getValue(), "", false, 1);
                if (rows.isEmpty()) continue;
                var row = rows.getFirst();
                var proof = LedgerMutationProof.read(row);
                if (!tx.incarnation().equals(proof.confirmation().incarnation())) throw invalid();
                var fields = new EnumMap<>(row.fields());
                Instant now = tx.now();
                fields.put(LedgerField.LEASE_UNTIL, now.plusSeconds(60).toString());
                var claimed = new LedgerEntry(row.id(), row.version() + 1, null, row.payload(), fields);
                if (!tx.compareAndSet(LedgerTable.OPERATION, row.version(), claimed)) throw invalid();
                return claimed;
            }
            return null;
        });
    }

    void acknowledge(LedgerEntry claim, SecurityMutationConfirmation.Receipt receipt) {
        var proof = LedgerMutationProof.read(claim).confirmation();
        proof.verify(receipt);
        var until = receipt.retainUntil();
        if (until.isBefore(proof.floor(settings.getMutationDays()))) throw invalid();
        var delay = ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.OPERATION, claim.id(), true).orElseThrow(LedgerMutationConfirmations::invalid);
            Instant now = tx.now();
            if (!claim.equals(row) || !tx.incarnation().equals(proof.incarnation())
                    || !Instant.parse(row.fields().get(LedgerField.LEASE_UNTIL)).isAfter(now)) throw invalid();
            var fields = new EnumMap<>(row.fields());
            fields.remove(LedgerField.LEASE_UNTIL);
            LedgerMutationProof.save(tx, row, fields, new LedgerMutationProof(proof, receipt));
            return Duration.between(proof.completedAt(), now);
        });
        Metrics.timer("ingot.security.retention.confirm.delay").record(delay);
    }

    private void backfill(SecurityMutationStatus state) {
        String cursor = history.getOrDefault(state, "");
        if (cursor == null) return;
        List<LedgerEntry> page = ledger.transaction(tx -> tx.confirmationPage(state.getValue(), cursor, true, 1));
        if (page.isEmpty()) {
            history.put(state, null);
            return;
        }
        var op = page.getFirst();
        try {
            var rows = ledger.transaction(tx -> tx.find(LedgerTable.OUTBOX, Map.of(LedgerField.OPERATION_ID, op.id()), 2, false));
            if (rows.size() != 1 || !LedgerOutboxStatus.DONE.getValue().equals(rows.getFirst().fields().get(LedgerField.STATUS))) throw invalid();
            var result = mutations.fetch(rows.getFirst().payload());
            ledger.transaction(tx -> {
                mutations.ready(tx, op, result, tx.now());
                return null;
            });
        } catch (RuntimeException uncertain) {
            log.warn("历史终态归属或结果无法证明，保留待核查");
            Metrics.counter("ingot.security.retention.history.protected").increment();
        }
        history.put(state, op.id());
    }

    private static IllegalStateException invalid() { return new IllegalStateException("Unconfirmed mutation retention"); }
}
