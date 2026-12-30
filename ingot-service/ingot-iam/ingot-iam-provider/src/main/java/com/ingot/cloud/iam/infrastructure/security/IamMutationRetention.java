package com.ingot.cloud.iam.infrastructure.security;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import com.ingot.cloud.iam.domain.security.MutationConfirmations;
import com.ingot.framework.commons.model.security.SecurityMutationConfirmation;
import com.ingot.framework.commons.model.security.SecurityMutationStatus;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionBatch;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties.Kind;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties.Mode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.ingot.cloud.iam.infrastructure.security.IamSecurityMutations.timestamp;
import static com.ingot.cloud.iam.infrastructure.security.IamSecurityMutations.unavailable;

/**
 * <p>确认和清理均只操作 IAM 本库。原变更、执行代次和待锁引用是不可跳过的保护条件。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@Slf4j
public final class IamMutationRetention implements MutationConfirmations {
    private final JdbcTemplate jdbc;
    private final IamSecurityMutations mutations;
    private final IamMutationStorageGuard guard;
    private final SecurityRetentionProperties settings;
    private final TransactionTemplate transactions;
    private final java.util.Map<SecurityMutationStatus, Position> cursors = new java.util.EnumMap<>(SecurityMutationStatus.class);
    private boolean rollbackFirst;

    /** 同一状态内用绝对截止和主键续扫。 */
    private record Position(LocalDateTime cutoff, String id) {}
    /** 已锁定的确认记录，不包含业务内容。 */
    private record Row(Position position, long fence, Instant confirmed, Instant deadline, Instant created) {}

    private final SecurityRetentionBatch.Progress progress = new SecurityRetentionBatch.Progress("iam_mutation");

    /** 每轮一个独立短事务，确认不复用业务事务。 */
    public IamMutationRetention(JdbcTemplate jdbc, IamSecurityMutations mutations, IamMutationStorageGuard guard,
                                SecurityRetentionProperties settings, PlatformTransactionManager manager) {
        if (settings.isConfirmationEnabled() && (settings.getAuthIncarnation() == null
                || settings.getAuthIncarnation().isBlank() || settings.getAuthIncarnation().startsWith("REPLACE_")))
            throw new IllegalArgumentException("An initialized Auth incarnation is required");
        this.jdbc = jdbc;
        this.mutations = mutations;
        this.guard = guard;
        this.settings = settings;
        transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transactions.setTimeout(5);
    }

    @Override
    public SecurityMutationConfirmation.Receipt confirm(SecurityMutationConfirmation proof) {
        if (!settings.isConfirmationEnabled() || proof == null || proof.request() == null || proof.days() < 90 || proof.fence() <= 0
                || proof.incarnation() == null || !proof.incarnation().equals(settings.getAuthIncarnation())
                || proof.completedAt() == null || proof.completedAt().getNano() % 1000 != 0) throw unavailable();
        return transactions.execute(status -> {
            guard.verify();
            String id = proof.request().id();
            var value = mutations.read(id, true);
            Instant now = mutations.now();
            if (!proof.matches(value) || proof.completedAt().isAfter(now) || referenced(id)) throw unavailable();
            var times = jdbc.queryForObject("SELECT updated_at,auth_retain_until FROM iam_security_mutation WHERE id=?",
                    (rs, index) -> new LocalDateTime[]{rs.getObject(1, LocalDateTime.class), rs.getObject(2, LocalDateTime.class)}, id);
            Instant existing = times[1] == null ? null : times[1].toInstant(ZoneOffset.UTC);
            // 首次确认冻结 updated_at，后续延长配置时仍以同一时刻计算。
            Instant anchor = times[0].toInstant(ZoneOffset.UTC);
            if (existing == null && anchor.isBefore(now)) anchor = now;
            int days = Math.max(proof.days(), settings.getMutationDays());
            if (proof.days() != settings.getMutationDays()) log.warn("双方变更保留期不同，采用较长期限 {} 天", days);
            Instant until = later(proof.floor(days), anchor.plus(Duration.ofDays(days)));
            if (existing == null || existing.isBefore(until)) {
                if (jdbc.update("UPDATE iam_security_mutation SET auth_retain_until=?,updated_at=? "
                        + "WHERE id=? AND status=? AND lease_fence=? AND auth_retain_until <=> ?",
                        timestamp(until), timestamp(anchor), id, proof.status().getValue(), proof.fence(), times[1]) != 1) throw unavailable();
            } else {
                until = existing;
            }
            return new SecurityMutationConfirmation.Receipt(proof, until);
        });
    }

    private boolean referenced(String id) {
        return !jdbc.queryForList("SELECT pending_auto_lock_id FROM fw_security_account_lock_state "
                + "WHERE pending_auto_lock_id=? LIMIT 1 FOR UPDATE", String.class, id).isEmpty();
    }

    /** 旧模式不删除 IAM 终态。任一保护或主库校验失败均不推断对端已确认。 */
    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    public synchronized void clean() {
        if (settings.paused() || settings.getMode() == Mode.LEGACY) return;
        var batch = new SecurityRetentionBatch("iam_mutation");
        var pending = new java.util.EnumMap<>(cursors);
        long stop = System.nanoTime() + Duration.ofMillis(settings.getBudgetMillis()).toNanos();
        try {
            transactions.executeWithoutResult(status -> {
                guard.verify();
                batch.check(jdbc, settings);
                Instant now = mutations.now();
                int remaining = settings.getBatchSize();
                var committed = SecurityMutationStatus.COMMITTED;
                var rollback = SecurityMutationStatus.ROLLED_BACK;
                for (var state : rollbackFirst ? List.of(rollback, committed) : List.of(committed, rollback)) {
                    if (remaining == 0) break;
                    long started = System.nanoTime();
                    var rows = page(state, cursors.get(state), now, remaining);
                    batch.add("lock_read_micros", (System.nanoTime() - started) / 1000);
                    if (rows.size() < remaining) pending.remove(state);
                    else pending.put(state, rows.getLast().position());
                    remaining -= rows.size();
                    for (Row row : rows) {
                        if (settings.paused() || System.nanoTime() > stop) throw unavailable();
                        var pos = row.position();
                        batch.count("due");
                        batch.count(settings.getCutoverAt() != null && !row.created().isBefore(settings.getCutoverAt())
                                ? "new" : "existing");
                        Instant minimum = later(row.confirmed(), row.deadline()).plus(Duration.ofDays(settings.getMutationDays()));
                        if (minimum.isAfter(pos.cutoff().toInstant(ZoneOffset.UTC))) {
                            batch.count("extended");
                            if (settings.enforce(Kind.MUTATION) && jdbc.update("UPDATE iam_security_mutation SET auth_retain_until=? "
                                    + "WHERE id=? AND status=? AND lease_fence=? AND auth_retain_until=?", timestamp(minimum),
                                    pos.id(), state.getValue(), row.fence(), pos.cutoff()) != 1) throw unavailable();
                            continue;
                        }
                        if (row.fence() <= 0 || referenced(pos.id())) {
                            batch.count("referenced");
                            continue;
                        }
                        batch.count("proposed");
                        if (!settings.enforce(Kind.MUTATION)) continue;
                        batch.eligible(pos.cutoff().toInstant(ZoneOffset.UTC), now);
                        if (jdbc.update("DELETE FROM iam_security_mutation WHERE id=? AND status=? AND lease_fence=? "
                                + "AND auth_retain_until=? AND auth_retain_until < UTC_TIMESTAMP(6)",
                                pos.id(), state.getValue(), row.fence(), pos.cutoff()) != 1) throw unavailable();
                        batch.count("deleted");
                    }
                }
            });
            rollbackFirst = !rollbackFirst;
            cursors.clear();
            cursors.putAll(pending);
            progress.committed(batch);
            progress.finish();
        } catch (RuntimeException failure) {
            settings.halt();
            io.micrometer.core.instrument.Metrics.counter("ingot.security.retention.failure", "family", "iam_mutation",
                    "cause", SecurityRetentionBatch.cause(failure)).increment();
            log.error("IAM 终态回收暂停，需核对主库和保护条件后重新预演");
        }
    }

    private List<Row> page(SecurityMutationStatus state, Position cursor, Instant now, int limit) {
        var args = new java.util.ArrayList<Object>(List.of(state.getValue(), timestamp(now)));
        String after = "";
        if (cursor != null) {
            after = " AND (auth_retain_until > ? OR (auth_retain_until = ? AND id > ?))";
            args.addAll(List.of(cursor.cutoff(), cursor.cutoff(), cursor.id()));
        }
        args.add(limit);
        return jdbc.query("SELECT id,auth_retain_until,lease_fence,updated_at,deadline,created_at FROM iam_security_mutation "
                + "FORCE INDEX (ix_mutation_confirmed) WHERE status=? AND auth_retain_until < ?" + after
                + " ORDER BY auth_retain_until,id LIMIT ? FOR UPDATE SKIP LOCKED",
                (rs, i) -> new Row(new Position(rs.getObject(2, LocalDateTime.class), rs.getString(1)), rs.getLong(3),
                        rs.getObject(4, LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        rs.getObject(5, LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        rs.getObject(6, LocalDateTime.class).toInstant(ZoneOffset.UTC)), args.toArray());
    }

    private static Instant later(Instant first, Instant second) { return first.isAfter(second) ? first : second; }
}
