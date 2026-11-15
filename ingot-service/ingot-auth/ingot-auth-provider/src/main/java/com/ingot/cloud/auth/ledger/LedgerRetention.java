package com.ingot.cloud.auth.ledger;

import java.time.Duration;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * <p>有界回收过期账本密文；永久保留撤销代次、跨库未决结果与尚未确认投递的任务。</p>
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@RequiredArgsConstructor
public final class LedgerRetention {
    /** 独立保留作业线程，不占用身份清理、投影及审计通道。 */
    public static final String SCHEDULER = "securityLedgerRetentionScheduler";
    private static final long INTERVAL_MILLIS = 60_000;
    private static final int BATCH = 100;
    private static final Duration CREDENTIAL_RETENTION = Duration.ofDays(30);
    private static final Duration DELIVERED_TASK_RETENTION = Duration.ofDays(365);
    private static final LedgerTable[] TABLES = {LedgerTable.TOKEN, LedgerTable.OPERATION, LedgerTable.SESSION,
            LedgerTable.CONTEXT, LedgerTable.BINDING, LedgerTable.SIGNING_KEY, LedgerTable.OUTBOX};
    private final JdbcSecurityLedger ledger;

    /** 每表独立短事务；相关会话仍存活、未知期限或任务未投递时不删除。 */
    @Scheduled(fixedDelay = INTERVAL_MILLIS, initialDelay = INTERVAL_MILLIS, scheduler = SCHEDULER)
    public void clean() {
        for (LedgerTable table : TABLES) {
            try {
                ledger.transaction(tx -> tx.purgeRetained(table,
                        tx.now().minus(table == LedgerTable.OUTBOX ? DELIVERED_TASK_RETENTION : CREDENTIAL_RETENTION), BATCH));
            } catch (RuntimeException unavailable) {
                log.warn("[SecurityLedger] retention deferred, table={}", table.getValue());
            }
        }
    }
}
