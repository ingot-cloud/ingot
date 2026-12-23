package com.ingot.framework.audit;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.IntSupplier;

import org.springframework.transaction.support.TransactionOperations;

/**
 * <p>本地审计归档与清理。每批独立事务，锁行、复制和删除须使用同一数据源。</p>
 *
 * @param <K> 服务本地的审计主键类型
 * @author jy
 * @since 1.0.0
 */
public abstract class AuditMaintenance<K> {
    private static final int BATCH_SIZE = 200;
    private static final int MAX_BATCHES = 10;

    /** 先清理到期归档，再转移在线日志。每轮固定选择边界，每批单独记录归档时间。 */
    protected final void runBatches(AuditRetention policy, Clock clock, TransactionOperations tx) {
        if (!policy.enabled()) return;
        Instant now = clock.instant();
        if (policy.archiveDays() > 0) {
            Instant expiresBefore = cutoff(now, policy.archiveDays());
            batches(tx, () -> {
                List<K> ids = lockExpired(expiresBefore, BATCH_SIZE);
                if (ids.isEmpty()) return 0;
                checkCount(ids.size(), purge(ids), "归档清理");
                return ids.size();
            });
        }
        if (!policy.hasOnlineExpiry()) return;
        batches(tx, () -> {
            List<K> ids = lockOnline(now, BATCH_SIZE);
            if (ids.isEmpty()) return 0;
            checkCount(ids.size(), archive(ids, clock.instant()), "归档复制");
            checkCount(ids.size(), removeOnline(ids), "在线清理");
            return ids.size();
        });
    }

    private static void batches(TransactionOperations tx, IntSupplier operation) {
        for (int batch = 0; batch < MAX_BATCHES; batch++) {
            int count = tx.execute(status -> operation.getAsInt());
            if (count < BATCH_SIZE) break;
        }
    }

    private static void checkCount(int expected, int actual, String operation) {
        if (actual != expected) throw new IllegalStateException("审计" + operation + "数量不一致");
    }

    /** 按整日计算包含边界的截止时间，永久保留的分类不得参与截止时间计算。 */
    protected static Instant cutoff(Instant now, int days) {
        if (days <= 0) throw new IllegalArgumentException("审计到期天数必须为正数");
        return now.minus(Duration.ofDays(days));
    }

    /** 按服务的分类期限和作用域锁定在线主键，跳过已锁定行。 */
    protected abstract List<K> lockOnline(Instant now, int limit);

    /** 复制选定主记录及关联明细，返回复制的主记录数。 */
    protected abstract int archive(List<K> ids, Instant archivedAt);

    /** 删除已完整复制的在线明细和主记录，返回删除的主记录数。 */
    protected abstract int removeOnline(List<K> ids);

    /** 按归档时间锁定截止点及以前的归档主键。 */
    protected abstract List<K> lockExpired(Instant cutoff, int limit);

    /** 永久清理本批到期归档，返回删除的主记录数。 */
    protected abstract int purge(List<K> ids);
}
