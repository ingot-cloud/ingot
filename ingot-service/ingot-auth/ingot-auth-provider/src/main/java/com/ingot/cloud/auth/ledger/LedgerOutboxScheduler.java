package com.ingot.cloud.auth.ledger;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.SmartInitializingSingleton;

/**
 * <p>提交信号与数据库到期时间共同驱动本机三个独立消费者，空闲等待不占 JDBC 连接。</p>
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@RequiredArgsConstructor
public final class LedgerOutboxScheduler implements LedgerOutboxSchedule, SmartInitializingSingleton, AutoCloseable {
    static final List<LedgerOutboxQueue> QUEUES = List.of(LedgerOutboxQueue.SECURITY, LedgerOutboxQueue.AUDIT, LedgerOutboxQueue.PROJECTION);
    static final long SECURITY_SCAN_MILLIS = 5_000;
    static final long DELIVERY_SCAN_MILLIS = 30_000;
    private static final long INITIAL_WAIT_MILLIS = LedgerReconciler.INTERVAL_MILLIS;
    private static final int JITTER_DIVISOR = 10;
    private static final long SHUTDOWN_WAIT_SECONDS = 30;
    private static final String QUEUE_TAG = "queue";
    private final JdbcSecurityLedger ledger;
    private final LedgerReconciler reconciler;
    private final MeterRegistry meters;
    private final ExecutorService workers = Executors.newFixedThreadPool(QUEUES.size(),
            Thread.ofPlatform().name("security-ledger-outbox-", 0).daemon().factory());
    private volatile boolean closed;

    /** 全部单例就绪后立即检查主库，之后接受本机事务提交通知。 */
    @Override public void afterSingletonsInstantiated() {
        ledger.outboxSignals.enable(true);
        QUEUES.forEach(queue -> workers.execute(() -> run(queue)));
    }

    private void run(LedgerOutboxQueue queue) {
        long maximum = queue == LedgerOutboxQueue.SECURITY ? SECURITY_SCAN_MILLIS : DELIVERY_SCAN_MILLIS;
        long idle = INITIAL_WAIT_MILLIS;
        var scans = meters.counter("ingot.auth.outbox.scans", QUEUE_TAG, queue.getValue());
        var processed = meters.counter("ingot.auth.outbox.claimed", QUEUE_TAG, queue.getValue());
        var errors = meters.counter("ingot.auth.outbox.scan.errors", QUEUE_TAG, queue.getValue());
        var misses = meters.counter("ingot.auth.outbox.unclaimed.scans", QUEUE_TAG, queue.getValue());
        boolean signalled = false;
        while (!closed) {
            try {
                long horizon = idle - ThreadLocalRandom.current().nextLong(idle / JITTER_DIVISOR + 1);
                scans.increment();
                long delay = signalled ? 0 : ledger.transaction(tx -> tx.nextOutboxDelayMillis(queue, horizon));
                if (delay == 0) {
                    int count = reconciler.processDue(queue, () -> !closed);
                    if (count > 0) {
                        processed.increment(count);
                        idle = INITIAL_WAIT_MILLIS;
                        signalled = count >= (ledger.clusterOutbox ? LedgerClusterClaims.SLOTS : LedgerReconciler.batchLimit(queue));
                        continue;
                    }
                    // 其他节点已领取或暂时无法处理。新提交的提示可以提前下一次检查。
                    misses.increment();
                    delay = signalled ? ledger.transaction(tx -> tx.nextOutboxDelayMillis(queue, horizon)) : INITIAL_WAIT_MILLIS;
                    if (delay == 0) delay = INITIAL_WAIT_MILLIS;
                }
                idle = Math.min(maximum, idle * 2);
                signalled = ledger.outboxSignals.await(queue, delay);
            } catch (RuntimeException failure) {
                signalled = false;
                errors.increment();
                log.warn("[SecurityLedger] outbox scan deferred, queue={}", queue);
                try {
                    TimeUnit.MILLISECONDS.sleep(idle);
                    idle = Math.min(maximum, idle * 2);
                } catch (InterruptedException stopping) {
                    Thread.currentThread().interrupt();
                    return;
                }
            } catch (InterruptedException stopping) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 停止接收唤醒，关闭工作线程；未确认记录按持久租约接管。 */
    @Override public void close() {
        closed = true;
        ledger.outboxSignals.enable(false);
        ledger.outboxSignals.wakeAll();
        workers.shutdown();
        try {
            if (!workers.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) workers.shutdownNow();
        } catch (InterruptedException interrupted) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
