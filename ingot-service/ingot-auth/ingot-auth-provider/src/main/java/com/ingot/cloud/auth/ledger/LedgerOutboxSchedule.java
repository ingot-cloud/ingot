package com.ingot.cloud.auth.ledger;

import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * <p>Auth 节点启动时选择一个 outbox 调度入口。</p>
 * @author jy
 * @since 1.0.0
 */
public interface LedgerOutboxSchedule {
    /**
     * <p>灰度回退路径，按现行周期与线程分工调用同一套账本处理逻辑。</p>
     * @author jy
     * @since 1.0.0
     */
    @RequiredArgsConstructor
    final class Fixed implements LedgerOutboxSchedule {
        private final LedgerReconciler reconciler;

        /** 定期收敛身份状态。 */
        @Scheduled(fixedDelay = LedgerReconciler.INTERVAL_MILLIS)
        public void security() { reconciler.reconcile(); }

        /** 独立投递审计。 */
        @Scheduled(fixedDelay = LedgerReconciler.INTERVAL_MILLIS, scheduler = LedgerReconciler.AUDIT_SCHEDULER)
        public void audit() { reconciler.reconcileAudit(); }

        /** 独立更新派生投影。 */
        @Scheduled(fixedDelay = LedgerReconciler.INTERVAL_MILLIS, scheduler = LedgerReconciler.PROJECTION_SCHEDULER)
        public void projection() { reconciler.reconcileProjections(); }
    }
}
