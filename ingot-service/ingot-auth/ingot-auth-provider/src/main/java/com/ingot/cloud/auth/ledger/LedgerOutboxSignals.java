package com.ingot.cloud.auth.ledger;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * <p>每个账本实例在业务提交后唤醒本机消费者，每通道至多积存一个提示。</p>
 * @author jy
 * @since 1.0.0
 */
final class LedgerOutboxSignals {
    private final EnumMap<LedgerOutboxQueue, Semaphore> signals = new EnumMap<>(LedgerOutboxQueue.class);
    private volatile boolean enabled;

    LedgerOutboxSignals() {
        for (var queue : LedgerOutboxScheduler.QUEUES) signals.put(queue, new Semaphore(0));
    }

    void enable(boolean enabled) { this.enabled = enabled; }

    void afterWrite(LedgerTable table, LedgerEntry row) {
        if (!enabled || table != LedgerTable.OUTBOX
                || !LedgerOutboxStatus.PENDING.getValue().equals(row.fields().get(LedgerField.STATUS))) return;
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        LedgerOutboxQueue queue;
        if (row.id().startsWith(LedgerProjections.OUTBOX_PREFIX)) queue = LedgerOutboxQueue.PROJECTION;
        else if (row.fields().containsKey(LedgerField.ROOT_ID) || row.fields().containsKey(LedgerField.OPERATION_ID)) queue = LedgerOutboxQueue.SECURITY;
        else queue = LedgerOutboxQueue.AUDIT;
        for (var sync : TransactionSynchronizationManager.getSynchronizations()) {
            if (sync instanceof Pending pending && pending.owner == this) {
                pending.queues.add(queue);
                return;
            }
        }
        TransactionSynchronizationManager.registerSynchronization(new Pending(this, queue));
    }

    private synchronized void wake(LedgerOutboxQueue queue) {
        Semaphore signal = signals.get(queue);
        if (signal.availablePermits() == 0) signal.release();
    }

    void wakeAll() { signals.keySet().forEach(this::wake); }

    boolean await(LedgerOutboxQueue queue, long delayMillis) throws InterruptedException {
        return signals.get(queue).tryAcquire(delayMillis, TimeUnit.MILLISECONDS);
    }

    /** 同一物理事务合并各通道通知；事务回滚时 Spring 直接释放该同步对象。 */
    private static final class Pending implements TransactionSynchronization {
        private final LedgerOutboxSignals owner;
        private final EnumSet<LedgerOutboxQueue> queues;

        Pending(LedgerOutboxSignals owner, LedgerOutboxQueue queue) {
            this.owner = owner;
            queues = EnumSet.of(queue);
        }

        @Override public void afterCommit() { queues.forEach(owner::wake); }
    }
}
