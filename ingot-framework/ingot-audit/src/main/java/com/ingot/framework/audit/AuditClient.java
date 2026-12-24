package com.ingot.framework.audit;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * <p>来源服务共用的模式选择和事务发件箱。网络请求只在后台投递或显式查询时发起。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class AuditClient {
    /** 仅在内部网络使用，凭据与浏览器会话完全独立。 */
    public static final String KEY_HEADER = "X-Audit-Key";
    private static final Logger LOG = LoggerFactory.getLogger(AuditClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final AuditMode mode;
    private final JdbcTemplate db;
    private final String endpoint;
    private final String key;
    private final HttpClient http;
    private final AtomicBoolean running = new AtomicBoolean();

    /** 读取共享配置，只有集中模式依赖服务地址与所属来源的凭据。 */
    public static AuditClient create(Environment env, JdbcTemplate db, AuditSource source) {
        var mode = env.getProperty("ingot.audit.mode", AuditMode.class, AuditMode.LOCAL);
        if (mode != AuditMode.CENTRAL) return new AuditClient(mode, null, null, null);
        String url = env.getRequiredProperty("ingot.audit.endpoint");
        String key = env.getRequiredProperty("AUDIT_" + source + "_KEY");
        var uri = URI.create(url);
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !(uri.getScheme().equals("https") || uri.getScheme().equals("http")) || key.isBlank() || key.length() < 32) {
            throw new IllegalArgumentException("审计中心地址或来源密钥无效");
        }
        db.queryForList("SELECT event_id FROM fw_audit_outbox WHERE 1=0");
        return new AuditClient(mode, db, url.replaceAll("/+$", "") + "/internal/audits/" + source, key);
    }

    /** 保留未引入中心的本地服务装配。 */
    public static AuditClient local() {
        return new AuditClient(AuditMode.LOCAL, null, null, null);
    }

    private AuditClient(AuditMode mode, JdbcTemplate db, String endpoint, String key) {
        this.mode = mode;
        this.db = db;
        this.endpoint = endpoint;
        this.key = key;
        this.http = mode == AuditMode.CENTRAL
                ? HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build() : null;
    }

    /** 当前实例固定的运行模式。 */
    public AuditMode mode() {
        return mode;
    }

    /** 与业务写入同库同事务，未落盘时让调用方回滚。 */
    public int enqueue(AuditDocument event) {
        if (mode != AuditMode.CENTRAL || !TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("集中审计需要业务事务");
        }
        try {
            // 首次投递也按到期时间排队，持续写入时不会挤占已到重试时间的积压。
            long now = System.currentTimeMillis();
            return db.update("INSERT INTO fw_audit_outbox(event_id,payload,created_at,retry_at) VALUES (?,?,?,?)",
                    event.id(), JSON.writeValueAsString(event), now, now);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("审计事件序列化失败");
        }
    }

    /** 查询已确认的中心记录，故障不降级为历史本地数据。 */
    public List<AuditDocument> search(AuditSearch query) {
        try {
            var response = post("/search", JSON.writeValueAsString(query));
            return Arrays.asList(JSON.readValue(response, AuditDocument[].class));
        } catch (JsonProcessingException ex) {
            throw new AuditUnavailable();
        }
    }

    private String post(String path, String body) {
        try {
            var request = HttpRequest.newBuilder(URI.create(endpoint + path)).timeout(Duration.ofSeconds(5))
                    .header(KEY_HEADER, key).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw new AuditUnavailable();
            return response.body();
        } catch (java.io.IOException ex) {
            throw new AuditUnavailable();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AuditUnavailable();
        }
    }

    /** 不占用业务服务的调度线程。多实例依赖数据库条件更新领取，超时后可重投。 */
    @Scheduled(fixedDelay = 1000)
    public void schedule() {
        if (mode != AuditMode.CENTRAL || !running.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                for (int i = 0; i < 10 && deliver() == 64; i++) {
                    // 限制单轮积压处理量。
                }
            } catch (RuntimeException ex) {
                LOG.warn("审计投递未确认，待发记录保留并退避重试，原因={}", ex.getClass().getSimpleName());
            } finally {
                running.set(false);
            }
        });
    }

    int deliver() {
        long now = System.currentTimeMillis();
        var batch = db.query("""
                SELECT event_id,payload,attempts FROM fw_audit_outbox
                WHERE retry_at<=? ORDER BY retry_at,created_at,event_id LIMIT 64
                """, (rs, row) -> new Pending(rs.getString(1), rs.getString(2), rs.getInt(3)), now);
        var claimed = batch.stream().filter(item -> db.update("""
                UPDATE fw_audit_outbox SET attempts=attempts+1,retry_at=?
                WHERE event_id=? AND retry_at<=?
                """, now + Math.min(300_000L, 10_000L << Math.min(5, item.attempts())), item.id(), now) == 1).toList();
        if (claimed.isEmpty()) return 0;
        var body = String.join(",", claimed.stream().map(Pending::body).toList());
        if (!Integer.toString(claimed.size()).equals(post("/batch", "[" + body + "]"))) {
            throw new AuditUnavailable();
        }
        db.batchUpdate("DELETE FROM fw_audit_outbox WHERE event_id=?",
                claimed.stream().map(item -> new Object[]{item.id()}).toList());
        return claimed.size();
    }

    /**
     * <p>已提交的待发快照及重试次数。</p>
     * @author jy
     * @since 1.0.0
     */
    private record Pending(String id, String body, int attempts) {
    }
}
