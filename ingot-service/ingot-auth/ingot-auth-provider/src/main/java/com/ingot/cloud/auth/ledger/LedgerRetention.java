package com.ingot.cloud.auth.ledger;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

import com.ingot.cloud.auth.ledger.JdbcSecurityLedger.Candidate;
import com.ingot.cloud.auth.ledger.JdbcSecurityLedger.Position;
import com.ingot.cloud.auth.ledger.LedgerRetentionGroup.Key;
import com.ingot.cloud.auth.ledger.LedgerRetentionGroup.Protected;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionBatch;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties.Kind;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties.Mode;
import io.micrometer.core.instrument.Metrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.TransactionTimedOutException;

/**
 * <p>固定延迟、逐表短事务。游标只在提交后推进，跳过的锁和受保护行在下一圈重访。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@RequiredArgsConstructor(access = lombok.AccessLevel.PACKAGE)
public final class LedgerRetention {
    public static final String SCHEDULER = "securityLedgerRetentionScheduler";
    // 预留至少一秒给当前子集的最后写入、提交与数据库往返。
    private static final int MAX_SCAN_MILLIS = 4000;
    private static final int MYSQL_NOWAIT = 3572;
    private static final List<LedgerTable> TABLES = List.of(LedgerTable.OUTBOX, LedgerTable.TOKEN,
            LedgerTable.OPERATION, LedgerTable.SESSION, LedgerTable.CONTEXT, LedgerTable.BINDING, LedgerTable.SIGNING_KEY);
    private static final List<Kind> CHANNELS = List.of(Kind.AUDIT, Kind.PROJECTION, Kind.SECURITY);
    private final JdbcSecurityLedger ledger;
    private final SecurityRetentionProperties settings;
    private final LedgerBffTransactions bff;
    private final LongSupplier nanoTime;
    private final Map<String, Position> cursors = new HashMap<>();
    private final Map<LedgerTable, SecurityRetentionBatch.Progress> progress = new EnumMap<>(LedgerTable.class);
    private int turn;

    LedgerRetention(JdbcSecurityLedger ledger) { this(ledger, new SecurityRetentionProperties()); }

    LedgerRetention(JdbcSecurityLedger ledger, SecurityRetentionProperties settings) {
        this(ledger, settings, null);
    }

    /** 保留期限使用数据库时间，执行预算独立使用单调时钟。 */
    public LedgerRetention(JdbcSecurityLedger ledger, SecurityRetentionProperties settings, LedgerBffTransactions bff) {
        this(ledger, settings, bff, System::nanoTime);
    }

    /** 暂停只影响物理清理。批次错误回滚该事务并锁存暂停，人工排查后再预演。 */
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000, scheduler = SCHEDULER)
    public void clean() { sweep(); }

    /** 仅本轮内存去重。隔离验收比对预演与实删集合，生产不记录主键。 */
    synchronized Set<Key> sweep() {
        var sweep = new Progress();
        for (var table : TABLES) {
            if (settings.paused()) break;
            try {
                sweepTable(table, sweep);
            } catch (RuntimeException failure) {
                settings.halt();
                String cause = failure instanceof CapacityRejected ? "capacity" : SecurityRetentionBatch.cause(failure);
                if (failure.getCause() instanceof LedgerCryptography.IntegrityFailure integrity)
                    cause = integrity.unavailableKey ? "key_unavailable" : "ciphertext";
                Metrics.counter("ingot.security.retention.failure", "family", table.getValue(), "cause", cause).increment();
                log.error("账本清理批次失败，暂停物理回收，表={} 原因={}", table.getValue(), cause);
            }
        }
        turn = (turn + 1) % CHANNELS.size();
        return sweep.proposed;
    }

    /** 只有满页的 Outbox 可续扫，每批重新经过主库、实例和容量守卫。 */
    private void sweepTable(LedgerTable table, Progress sweep) {
        boolean outbox = table == LedgerTable.OUTBOX;
        int batches = outbox ? settings.getOutboxBatches() : 1;
        long stop = outbox ? deadline() : 0;
        var rounds = progress.computeIfAbsent(table, key -> new SecurityRetentionBatch.Progress(key.getValue()));
        for (int index = 0; index < batches; index++) {
            if (settings.paused() || (outbox && expired(stop))) break;
            var stats = new SecurityRetentionBatch(table.getValue());
            Batch committed;
            long until = outbox ? stop : deadline();
            try {
                committed = ledger.transaction(tx -> scanBatch(tx, table, stats, sweep, until));
            } catch (Deferred retry) {
                // 已回滚，绝不发布该批删除数或游标。只记一次无进展及原因，继续其他表。
                var deferred = new SecurityRetentionBatch(table.getValue());
                deferred.count("scan_deferred");
                deferred.count(retry.getMessage());
                rounds.committed(deferred);
                break;
            }
            committed.publish(table);
            rounds.committed(stats);
            if (stats.total("due") < settings.getBatchSize()) break;
        }
        rounds.finish();
    }

    private Batch scanBatch(JdbcSecurityLedger tx, LedgerTable table, SecurityRetentionBatch stats,
                            Progress sweep, long stop) {
        try {
            tx.checkRetention(stats, settings);
        } catch (IllegalStateException rejected) {
            if (settings.paused()) throw rejected;
            throw new CapacityRejected(rejected);
        }
        var batch = new Batch(tx, tx.now(), stats, sweep, stop);
        // 仅在主库、实例、容量检查通过后识别可重试异常。提交失败或结果未知仍暂停。
        try {
            batch.scan(table);
            return batch;
        } catch (TransactionTimedOutException | QueryTimeoutException timeout) {
            throw new Deferred("timeout", timeout);
        } catch (PessimisticLockingFailureException lock) {
            throw new Deferred("lock", lock);
        } catch (org.springframework.dao.DataAccessException failure) {
            if (failure.getCause() instanceof java.sql.SQLException sql && sql.getErrorCode() == MYSQL_NOWAIT)
                throw new Deferred("lock", failure);
            throw failure;
        }
    }

    /** 容量守卫的明确拒绝，与密文、主库异常分别计数。 */
    private static final class CapacityRejected extends RuntimeException {
        CapacityRejected(IllegalStateException cause) { super(cause); }
    }

    /** 仅在事务体内触发，事务管理器确认回滚成功后才允许下一轮重试。 */
    private static final class Deferred extends RuntimeException {
        Deferred(String reason, Throwable cause) { super(reason, cause); }
    }

    private long deadline() {
        return nanoTime.getAsLong() + Duration.ofMillis(Math.min(MAX_SCAN_MILLIS, settings.getBudgetMillis())).toNanos();
    }

    private boolean expired(long stop) { return nanoTime.getAsLong() - stop >= 0; }

    /** 本轮已提交的进度与当前事务内的增量分开保存。 */
    private static final class Progress {
        private final Map<LedgerTable, Integer> removed = new EnumMap<>(LedgerTable.class);
        private final Set<Key> proposed = new HashSet<>();
        private final Set<Key> examined = new HashSet<>();
        private final Set<Key> large = new HashSet<>();
        private final Set<Key> released = new HashSet<>();
        private final Set<Kind> drained = EnumSet.noneOf(Kind.class);
    }

    static boolean due(Instant now, Instant base, int days) {
        return now.isAfter(base.plus(Duration.ofDays(days)));
    }

    @RequiredArgsConstructor
    private final class Batch {
        private final JdbcSecurityLedger tx;
        private final Instant now;
        private final SecurityRetentionBatch stats;
        private final Progress sweep;
        private final long stop;
        private final Progress delta = new Progress();
        private final Map<String, Position> next = new HashMap<>(cursors);
        private final Map<String, LedgerRetentionGroup> deliveries = new HashMap<>();
        private final Set<Key> blocked = new HashSet<>();
        private long oldestGroupSeconds;
        private int remaining = settings.getBatchSize();
        private int chainRemaining = settings.getBatchSize();

        void publish(LedgerTable family) {
            cursors.clear();
            cursors.putAll(next);
            delta.removed.forEach((table, count) -> sweep.removed.merge(table, count, Integer::sum));
            sweep.proposed.addAll(delta.proposed);
            sweep.examined.addAll(delta.examined);
            sweep.large.addAll(delta.large);
            if (!delta.large.isEmpty()) Metrics.summary("ingot.security.retention.oversize.age.seconds",
                    "family", family.getValue()).record(oldestGroupSeconds);
            sweep.released.addAll(delta.released);
            sweep.drained.addAll(delta.drained);
        }

        void scan(LedgerTable table) {
            if (table == LedgerTable.OUTBOX) {
                for (int i = 0; i < CHANNELS.size() && remaining > 0; i++) {
                    var channel = CHANNELS.get((turn + i) % CHANNELS.size());
                    if (sweep.drained.contains(channel)) continue;
                    page(table, channel.name(), now.minus(Duration.ofDays(scanDays(channel))));
                    if (remaining > 0) delta.drained.add(channel);
                }
            } else {
                int days = switch (table) {
                    case OPERATION -> 0; // 变更回执的截止已含双方约定期限。
                    case SIGNING_KEY -> scanDays(Kind.SIGNING);
                    default -> scanDays(Kind.CHAIN);
                };
                page(table, "", now.minus(Duration.ofDays(days)));
            }
            if (settings.paused()) throw new IllegalStateException("Paused");
        }

        // 只有预演才提前扫描短期候选。否则游标会越过刚到旧期限的行，直到整圈扫描结束。
        private int scanDays(Kind kind) {
            return settings.days(kind, settings.getMode() == Mode.OBSERVE);
        }

        private void page(LedgerTable table, String channel, Instant before) {
            if (expired(stop)) {
                remaining = 0;
                stats.count("budget");
                return;
            }
            String name = table.name() + channel;
            long started = System.nanoTime();
            var page = tx.retentionPage(table, channel, before, cursors.get(name), remaining);
            stats.add("lock_read_micros", (System.nanoTime() - started) / 1000);
            remaining -= page.size();
            for (var candidate : page) {
                if (expired(stop)) {
                    remaining = 0;
                    stats.count("scan_deferred");
                    return;
                }
                next.put(name, candidate.position());
                var row = candidate.entry();
                stats.count("due");
                String cohort = settings.getCutoverAt() != null && !candidate.created().isBefore(settings.getCutoverAt())
                        ? "new" : "existing";
                stats.count(cohort);
                stats.add(cohort + "_bytes", candidate.bytes());
                var key = new Key(table, row.id());
                if (sweep.proposed.contains(key) || delta.proposed.contains(key)) continue;
                try {
                    inspect(table, channel, candidate);
                } catch (Protected reason) {
                    stats.count("protected");
                    stats.count(reason.getMessage());
                }
            }
            if (remaining > 0) next.remove(name);
        }

        private void inspect(LedgerTable table, String channel, Candidate candidate) {
            var row = candidate.entry();
            Key key = new Key(table, row.id());
            if (table == LedgerTable.SIGNING_KEY) {
                if (tx.currentSigningKey(row.id())) throw new Protected("pointer");
                consider(Kind.SIGNING, candidate.position().time(), Map.of(key, row));
            } else if (table == LedgerTable.OPERATION && row.id().startsWith(JwtKeyJournal.PREFIX)) {
                var op = JwtKeyJournal.audit(row).operation();
                if (!(JwtKeyJournal.APPLIED.equals(op.status()) || JwtKeyJournal.PENDING.equals(op.status()))
                        || !("JWK_" + op.status()).equals(row.fields().get(LedgerField.STATUS))
                        || !row.id().equals(JwtKeyJournal.PREFIX + op.requestId())) throw new Protected("key_workflow");
                consider(Kind.SIGNING, op.expiresAt().isAfter(row.expiresAt()) ? op.expiresAt() : row.expiresAt(), Map.of(key, row));
            } else if (table == LedgerTable.OPERATION && LedgerMutationProof.present(row)) {
                var proof = LedgerMutationProof.read(row);
                var confirmation = proof.confirmation();
                if (proof.receipt() == null || !tx.incarnation().equals(confirmation.incarnation())
                        || !key.id().equals(tx.digest(LedgerMutationFences.OP_PURPOSE, confirmation.request().id())))
                    throw new IllegalStateException("Unconfirmed operation");
                var task = LedgerMutationFences.completedTask(tx, row.id(), confirmation.request());
                if (Instant.parse(task.fields().get(LedgerField.AVAILABLE_AT)).isAfter(confirmation.completedAt()))
                    throw new Protected("inconsistent");
                var effective = proof.extend(settings.getMutationDays());
                if (!effective.equals(proof) && !now.isAfter(effective.cutoff())) {
                    if (settings.enforce(Kind.MUTATION)) LedgerMutationProof.save(tx, row, row.fields(), effective);
                    throw new Protected("extended");
                }
                consider(Kind.MUTATION, effective.cutoff(), Map.of(key, row, new Key(LedgerTable.OUTBOX, task.id()), task));
            } else if (table == LedgerTable.OPERATION && settings.enforce(Kind.CHAIN) && bff != null
                    && bff.expireUnissuedLogin(tx, row, now)) {
                // 先结束意图。当前轮不扩大实删集合，后续轮次再核验完整引用链与保留期。
                delta.released.add(key);
                stats.count("expired_unissued");
            } else {
                inspectIdentity(table, row, key, channel);
            }
        }

        private void inspectIdentity(LedgerTable table, LedgerEntry row, Key key, String channel) {
            LedgerDelivery delivery = null;
            if (table == LedgerTable.OUTBOX) {
                delivery = LedgerDelivery.verified(row);
                if (delivery == null || !delivery.kind().name().equals(channel)) throw new Protected("unproven");
            }
            if (delivery == null && (sweep.examined.contains(key) || delta.examined.contains(key) || blocked.contains(key))) {
                stats.count("revisited");
                return;
            }
            String context = row.fields().get(LedgerField.ROOT_ID);
            boolean reusable = delivery != null && context != null && !row.fields().containsKey(LedgerField.OPERATION_ID);
            var group = reusable ? deliveries.get(context) : null;
            Instant base;
            if (group != null) {
                base = group.verifyDelivery(row, delivery);
                stats.count("reused");
            } else {
                group = new LedgerRetentionGroup(tx, now, () -> expired(stop));
                try {
                    base = group.inspect(table, row, delivery);
                } catch (Protected reason) {
                    if (delivery == null) blocked.addAll(group.rows().keySet());
                    throw reason;
                }
                if (delivery != null) {
                    // 多次登录可在同一绑定下产生多个根。跨表只记本轮跳过的键，绝不据此批准实删。
                    delta.examined.addAll(group.rows().keySet());
                    if (reusable) {
                        for (var identity : group.rows().keySet()) {
                            if (identity.table() == LedgerTable.CONTEXT) deliveries.put(identity.id(), group);
                        }
                    }
                }
                if (group.rows().size() > settings.getBatchSize()) largeGroup(group, base);
            }
            if (delivery == null) {
                var identities = group.rows().keySet();
                delta.examined.addAll(identities);
                if (!Collections.disjoint(identities, sweep.released)
                        || !Collections.disjoint(identities, delta.released)) throw new Protected("released");
                considerChain(group, base);
            } else {
                consider(delivery.kind(), base, Map.of(key, row));
                String root = row.fields().get(LedgerField.ROOT_ID);
                String op = row.fields().get(LedgerField.OPERATION_ID);
                if (root != null) delta.released.add(new Key(LedgerTable.CONTEXT, root));
                if (op != null) delta.released.add(new Key(LedgerTable.OPERATION, op));
            }
        }

        private void largeGroup(LedgerRetentionGroup group, Instant base) {
            stats.count("oversize");
            var ids = group.rows().keySet();
            if (!Collections.disjoint(ids, sweep.large) || !Collections.disjoint(ids, delta.large)) return;
            delta.large.addAll(ids);
            stats.count("oversize_groups");
            oldestGroupSeconds = Math.max(oldestGroupSeconds, Duration.between(base, now).getSeconds());
        }

        private void considerChain(LedgerRetentionGroup group, Instant base) {
            if (!due(now, base, settings.days(Kind.CHAIN, true))) throw new Protected("not_due");
            boolean large = group.rows().size() > settings.getBatchSize();
            var unit = large ? group.slice(settings.getBatchSize()) : group.rows();
            if (unit.isEmpty()) {
                // 已过期绑定可能仍指向最后的登录，闭环贯穿整条历史。只解除入口，下一轮重新验全组。
                if (!due(now, base, settings.days(Kind.CHAIN, false))) throw new Protected("not_due");
                detachExpiredPointer(group);
                return;
            }
            consider(Kind.CHAIN, base, unit);
            chainRemaining -= unit.size();
            if (large) stats.count("sliced");
        }

        private void detachExpiredPointer(LedgerRetentionGroup group) {
            for (var item : group.rows().entrySet()) {
                var row = item.getValue();
                if (item.getKey().table() != LedgerTable.BINDING || !row.fields().containsKey(LedgerField.CURRENT_CONTEXT)) continue;
                var fields = new EnumMap<>(row.fields());
                fields.remove(LedgerField.CURRENT_CONTEXT);
                fields.compute(LedgerField.SLOT_EPOCH, (k, v) -> Long.toString(Math.incrementExact(Long.parseLong(v))));
                if (expired(stop)) throw new Protected("scan_deferred");
                if (!tx.compareAndSet(LedgerTable.BINDING, row.version(), new LedgerEntry(row.id(), row.version() + 1,
                        row.expiresAt(), row.payload(), fields)))
                    throw new OptimisticLockingFailureException("Expired binding changed");
                stats.count("detached");
                return;
            }
            throw new Protected("inseparable");
        }

        private void consider(Kind kind, Instant base, Map<Key, LedgerEntry> group) {
            boolean mutation = kind == Kind.MUTATION;
            if (!due(now, base, mutation ? 0 : settings.days(kind, true))) throw new Protected("not_due");
            delta.proposed.addAll(group.keySet());
            stats.add("proposed_" + kind.name(), group.size());
            if (mutation ? !settings.enforce(kind) : !due(now, base, settings.days(kind, false))) return;
            stats.eligible(base.plus(Duration.ofDays(mutation ? 0 : settings.days(kind, false))), now);
            if (kind == Kind.CHAIN && group.size() > chainRemaining) throw new Protected("budget");
            var counts = new EnumMap<LedgerTable, Integer>(LedgerTable.class);
            for (Key key : group.keySet()) counts.merge(key.table(), 1, Integer::sum);
            for (var count : counts.entrySet()) {
                var table = count.getKey();
                // 额外额度仅限 Outbox 自身的满页续扫，关联变更仍受原单批上限约束。
                int batches = table == LedgerTable.OUTBOX && !mutation ? settings.getOutboxBatches() : 1;
                int inBatch = count.getValue() + delta.removed.getOrDefault(table, 0);
                if (inBatch > settings.getBatchSize()
                        || inBatch + sweep.removed.getOrDefault(table, 0) > batches * settings.getBatchSize())
                    throw new Protected("budget");
            }
            // 软预算只在原子单元开始前检查。开始后交由事务硬超时保证整体回滚。
            if (expired(stop)) throw new Protected("scan_deferred");
            for (LedgerTable table : TABLES) {
                for (var entry : group.entrySet()) {
                    if (entry.getKey().table() != table) continue;
                    if (settings.paused()) throw new IllegalStateException("Interrupted retention group");
                    tx.removeRetained(table, entry.getValue());
                    delta.removed.merge(table, 1, Integer::sum);
                    stats.count("deleted");
                }
            }
        }
    }
}
