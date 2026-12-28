package com.ingot.cloud.auth.ledger;

import java.time.Duration;
import java.time.Instant;

import io.micrometer.core.instrument.Metrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * <p>恢复期结束只擦除交付材料，独立于物理保留。实时和补扫游标分开，旧数据不会占满实时页。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@RequiredArgsConstructor
public final class LedgerRecoveryErasure {
    /** 与 P4 物理清理分开调度，批量删除不阻塞恢复期收尾。 */
    public static final String SCHEDULER = "securityLedgerRecoveryScheduler";
    static final int LIMIT = 100;
    private static final long INTERVAL = 30_000;
    private static final Duration OVERDUE = Duration.ofMillis(INTERVAL * 2);
    private final JdbcSecurityLedger ledger;
    private final LedgerBffTransactions bff;
    private final LedgerProperties settings;
    private final LedgerOperationCodec operations = new LedgerOperationCodec();
    private JdbcSecurityLedger.Position recent;
    private JdbcSecurityLedger.Position history;
    private Instant revisitHistory;
    private boolean stopped;

    /** 每轮至多两页，先实时再历史。停用和故障均不改变实际恢复截止。 */
    @Scheduled(fixedDelay = INTERVAL, initialDelay = INTERVAL, scheduler = SCHEDULER)
    public synchronized void sweep() {
        if (stopped || !settings.isRecoveryErasureEnabled()) return;
        long stop = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        try {
            Instant now = ledger.transaction(JdbcSecurityLedger::now);
            Instant edge = now.minus(OVERDUE);
            if (recent == null) recent = new JdbcSecurityLedger.Position(edge, "");
            recent = page(recent, now, stop, false);
            if (System.nanoTime() < stop && (revisitHistory == null || !now.isBefore(revisitHistory))) {
                history = page(history, edge, stop, true);
            }
        } catch (RuntimeException failure) {
            stopped = true;
            bff.pauseCompaction();
            Metrics.counter("ingot.security.bff.erasure.failure").increment();
            log.error("恢复材料核验失败，暂停本节点新格式写入和擦除，请核查实例、索引、密钥与关联");
        }
    }

    private JdbcSecurityLedger.Position page(JdbcSecurityLedger.Position from, Instant until, long stop, boolean historical) {
        var rows = ledger.transaction(tx -> tx.recoveryPage(from, until, LIMIT));
        JdbcSecurityLedger.Position cursor = from;
        for (var row : rows) {
            if (System.nanoTime() >= stop || !settings.isRecoveryErasureEnabled()) {
                Metrics.counter("ingot.security.bff.erasure.deferred").increment();
                return cursor;
            }
            Instant expiry = Instant.parse(row.fields().get(LedgerField.RECOVERY_EXPIRES_AT));
            var result = operations.decode(row.payload()).getCompletion();
            if (result != null && !result.erased()) {
                if (historical || Duration.between(expiry, until).compareTo(OVERDUE) > 0) {
                    Metrics.counter("ingot.security.bff.erasure.overdue").increment();
                    log.warn("发现超过两轮仍未擦除的 BFF 恢复材料");
                }
                if (Boolean.TRUE.equals(ledger.transaction(tx -> bff.eraseExpired(tx, row))))
                    Metrics.counter("ingot.security.bff.erasure.completed").increment();
                else if (ledger.transaction(tx -> tx.read(LedgerTable.OPERATION, row.id(), false))
                        .filter(latest -> !LedgerBffPayloads.completion(latest.payload()).erased()).isPresent()) {
                    Metrics.counter("ingot.security.bff.erasure.deferred").increment();
                    return cursor;
                }
            }
            cursor = new JdbcSecurityLedger.Position(expiry, row.id());
        }
        // 历史轮末回绕以重访版本冲突和延迟提交；实时游标只向前。
        if (rows.size() == LIMIT) return cursor;
        if (!historical) return new JdbcSecurityLedger.Position(until, "");
        // 仅完整扫到历史尾页才退避。首行冲突时 cursor 也可能为空，下一轮必须立即重试。
        revisitHistory = until.plus(OVERDUE).plus(Duration.ofHours(1));
        return null;
    }
}
