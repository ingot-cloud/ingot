package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;

/**
 * <p>每个节点按通道预留两个执行槽，事务提交后立即处理已领取任务。</p>
 * @author jy
 * @since 1.0.0
 */
@Slf4j
final class LedgerClusterClaims {
    static final int SLOTS = 2;
    private final EnumMap<LedgerOutboxQueue, Lane> lanes = new EnumMap<>(LedgerOutboxQueue.class);

    LedgerClusterClaims() {
        for (var queue : LedgerOutboxScheduler.QUEUES) lanes.put(queue, new Lane());
    }

    private static final class Lane {
        final ReentrantLock slots = new ReentrantLock();
        final EnumMap<LedgerOutboxStatus, JdbcSecurityLedger.OutboxPosition> cursors = new EnumMap<>(LedgerOutboxStatus.class);
        boolean expiredFirst;
    }

    int process(JdbcSecurityLedger ledger, LedgerOutboxQueue queue, BooleanSupplier accepting, Consumer<LedgerEntry> execute) {
        Lane lane = lanes.get(queue);
        if (!lane.slots.tryLock()) return 0;
        try {
            if (!accepting.getAsBoolean() || Thread.currentThread().isInterrupted()) return 0;
            var cursors = new EnumMap<>(lane.cursors);
            List<LedgerEntry> rows = ledger.transaction(tx -> {
                Instant now = tx.now();
                var batch = new ArrayList<LedgerEntry>(SLOTS);
                var pending = LedgerOutboxStatus.PENDING;
                var expired = LedgerOutboxStatus.RUNNING;
                select(tx, queue, lane.expiredFirst ? expired : pending, now, cursors, batch);
                if (batch.size() < SLOTS) select(tx, queue, lane.expiredFirst ? pending : expired, now, cursors, batch);
                return batch;
            });
            lane.expiredFirst = !lane.expiredFirst;
            lane.cursors.clear();
            lane.cursors.putAll(cursors);
            if (rows.isEmpty()) return 0;
            if (rows.size() == 1) execute.accept(rows.getFirst());
            else {
                var second = CompletableFuture.runAsync(() -> execute.accept(rows.getLast()), Thread::startVirtualThread);
                try { execute.accept(rows.getFirst()); }
                finally { second.join(); }
            }
            return rows.size();
        } finally {
            lane.slots.unlock();
        }
    }

    private void select(JdbcSecurityLedger tx, LedgerOutboxQueue queue, LedgerOutboxStatus state, Instant now,
            EnumMap<LedgerOutboxStatus, JdbcSecurityLedger.OutboxPosition> cursors, List<LedgerEntry> batch) {
        var previous = cursors.remove(state);
        var candidates = tx.lockOutbox(queue, state, now, previous, SLOTS - batch.size());
        int invalid = 0;
        for (var candidate : candidates) {
            if (candidate.entry() != null) {
                try {
                    var lease = LedgerReconciler.claimLocked(tx, candidate.entry(), now);
                    if (lease != null) batch.add(lease);
                    continue;
                } catch (NumberFormatException | ArithmeticException invalidCounter) {
                    // 无法推进历史行计数器，维持原行并继续本批。
                }
            }
            // 只在进程内越过异常位置，扫描到尾部后重新核验。
            cursors.put(state, candidate.position());
            invalid++;
        }
        if (invalid > 0) log.warn("[SecurityLedger] {} invalid outbox rows retained, queue={}, state={}", invalid, queue, state);
    }
}
