package com.ingot.framework.security.oauth2.server.authorization;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import com.alibaba.druid.pool.DruidDataSource;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Metrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * <p>单个短事务内聚合脱敏统计，提交后才发布。保护原因只使用固定分类。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Slf4j
public final class SecurityRetentionBatch {
    private static final Map<String, AtomicInteger> STALLS = new ConcurrentHashMap<>();
    private final Map<String, Long> counts = new HashMap<>();
    private final String family;
    private long oldest;
    private final long started = System.nanoTime();

    /** 以表或通道为标签，不记录业务 ID。 */
    public SecurityRetentionBatch(String family) { this.family = family; }

    /** 已经由本地事务守卫核对主库后，再核对在线负载、复制与连接池。 */
    public void check(JdbcTemplate jdbc, SecurityRetentionProperties settings) {
        if (settings.paused()) throw new IllegalStateException("Retention paused");
        long running = jdbc.queryForObject("SELECT CAST(VARIABLE_VALUE AS UNSIGNED) FROM performance_schema.global_status "
                + "WHERE VARIABLE_NAME='Threads_running'", Long.class);
        long queue = jdbc.queryForObject("SELECT COALESCE(MAX(COUNT_TRANSACTIONS_IN_QUEUE + "
                + "COUNT_TRANSACTIONS_REMOTE_IN_APPLIER_QUEUE),0) FROM performance_schema.replication_group_member_stats", Long.class);
        if (running > settings.getMaxRunningThreads() || queue > settings.getMaxReplicationQueue()
                || saturated(jdbc.getDataSource())) {
            throw new IllegalStateException("Retention capacity guard");
        }
    }

    /** 只检查当前业务连接池，独立文件池的等待不计入账本连接。 */
    static boolean saturated(javax.sql.DataSource source) {
        if (source instanceof DruidDataSource druid)
            return druid.getNotEmptyWaitThreadCount() > 0 || druid.getActiveCount() >= druid.getMaxActive();
        if (source instanceof HikariDataSource hikari) {
            var pool = hikari.getHikariPoolMXBean();
            return pool == null || pool.getThreadsAwaitingConnection() > 0
                    || pool.getActiveConnections() >= hikari.getMaximumPoolSize();
        }
        // 隔离 JDBC 用例使用非池化直连，没有池等待队列。
        return !(source instanceof org.springframework.jdbc.datasource.DriverManagerDataSource);
    }

    /** 累加本批观测值。 */
    public void count(String reason) { add(reason, 1); }
    /** 只记录聚合数量及字节。 */
    public void add(String reason, long value) { counts.merge(reason, value, Long::sum); }
    /** 便于预演和实删对照。 */
    public long total(String reason) { return counts.getOrDefault(reason, 0L); }
    /** 可删年龄按数据库时钟计算。 */
    public void eligible(Instant cutoff, Instant now) {
        count("eligible");
        oldest = Math.max(oldest, Duration.between(cutoff, now).getSeconds());
    }
    /** 只输出固定维度，避免把密文、主键和 SQL 内容带入告警。 */
    public static String cause(RuntimeException failure) {
        if (failure instanceof org.springframework.dao.OptimisticLockingFailureException) return "version";
        if (failure instanceof org.springframework.dao.PessimisticLockingFailureException) return "lock";
        if (failure instanceof org.springframework.dao.DataAccessResourceFailureException) return "integrity_or_authority";
        return "guard";
    }

    /** 提交后发布统计，不把预演未删除计入停滞。 */
    public void publish() {
        Long lockMicros = counts.remove("lock_read_micros");
        if (lockMicros != null) Metrics.timer("ingot.security.retention.locked.read", "family", family)
                .record(lockMicros, java.util.concurrent.TimeUnit.MICROSECONDS);
        counts.forEach((reason, value) -> Metrics.counter("ingot.security.retention.rows", "family", family,
                "outcome", reason).increment(value));
        Metrics.summary("ingot.security.retention.oldest.seconds", "family", family).record(oldest);
        Metrics.timer("ingot.security.retention.batch", "family", family)
                .record(System.nanoTime() - started, java.util.concurrent.TimeUnit.NANOSECONDS);
        AtomicInteger stalls = STALLS.computeIfAbsent(family, ignored -> new AtomicInteger());
        if (total("eligible") == 0 || total("deleted") > 0) stalls.set(0);
        else if (stalls.incrementAndGet() >= 3) log.error("保留作业连续三轮无进展，类别={}", family);
        if (!counts.isEmpty()) log.info("保留作业类别={} 计数={} 最老可删秒数={}", family, counts, oldest);
    }
}
