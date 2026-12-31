package com.ingot.cloud.auth.ledger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.commons.model.security.SessionRevokeReason;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>启动三个实际 Auth Boot JAR。受控 HTTP 接收端在审计接纳后阻塞响应，验证退出和迟到完成。</p>
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named = "LEDGER_TEST_AUTH_JAR", matches = ".+")
@EnabledIfEnvironmentVariable(named = "LEDGER_TEST_REDIS_PORT", matches = "[0-9]+")
class LedgerOutboxFailoverIntegrationTest extends LedgerMysqlFixture {
    private record Call(int node, String event, CountDownLatch reply) {}
    private final List<Process> processes = new ArrayList<>();
    private final boolean mixed = Boolean.parseBoolean(System.getenv("LEDGER_TEST_OUTBOX_MIXED"));
    private final java.util.concurrent.atomic.AtomicBoolean interruptAdmission = new java.util.concurrent.atomic.AtomicBoolean();
    private final Map<String, String> peerKeys = new HashMap<>();
    private final BlockingQueue<Call> attempts = new LinkedBlockingQueue<>();
    private final List<HttpServer> receivers = new ArrayList<>();
    private final List<URI> health = new ArrayList<>();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path temp;

    @Test void threeAuthProcessesRecoverAndRejectLateCompletion() throws Exception {
        var handlers = Executors.newVirtualThreadPerTaskExecutor();
        try {
            jdbc.execute("CREATE TABLE test_audit_receipts (event_id varchar(128) PRIMARY KEY, deliveries int NOT NULL)");
            for (var key : List.of("BFF_AUTHORITY", "GATEWAY_AUTHORITY", "IAM_AUTHORITY", "MEMBER_AUTHORITY",
                    "FILE_ENTRY_AUTHORITY", "FILE_AUTHORITY",
                    "SECURITY_AUTHORITY", "AUTH_MUTATION", "IAM_MUTATION"))
                peerKeys.put(key + "_HMAC_KEY", Base64.getEncoder().encodeToString(UUID.randomUUID().toString().getBytes()));
            for (int i = 0; i < 3; i++) health.add(start(i, handlers));
            for (int i = 0; i < health.size(); i++) {
                var endpoint = health.get(i);
                var process = processes.get(i);
                waitFor(() -> {
                    assertTrue(process.isAlive(), "Auth exited before readiness");
                    return ready(endpoint);
                }, 90);
            }
            for (String stage : List.of("acquire", "hold", "execute", "commit")) {
                URI metric = health.getFirst().resolve("/actuator/metrics/ingot.auth.jdbc.duration?tag=stage:" + stage);
                waitFor(() -> count(metric) > 0, 10);
            }
            // 先保留原进程，把首次成功响应延迟到新 fence 已提交后再放行。
            exercise(false);
            // 随后强制终止首个持有者，另外两个独立实例继续消费。
            exercise(true);
            assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM test_audit_receipts", Integer.class));
            assertEquals(mixed ? 3 : 4, jdbc.queryForObject("SELECT SUM(deliveries) FROM test_audit_receipts", Integer.class));
            assertEquals(2, processes.stream().filter(Process::isAlive).count());
            for (int i = 0; i < processes.size(); i++)
                if (processes.get(i).isAlive()) assertTrue(ready(health.get(i)), "surviving Auth lost readiness");
            assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox WHERE outbox_channel='AUDIT' AND status='DONE' AND attempts=2 AND lease_fence=2", Integer.class));
        } finally {
            for (var process : processes) process.destroyForcibly();
            for (var process : processes) assertTrue(process.waitFor(15, TimeUnit.SECONDS));
            receivers.forEach(server -> server.stop(0));
            handlers.shutdownNow();
        }
    }

    private void exercise(boolean crash) throws Exception {
        interruptAdmission.set(mixed && crash);
        ledger.transaction(tx -> {
            LedgerAuditOutbox.revoked(tx, OnlineToken.builder().userId(1L).tenantId(2L).clientId("test").build(),
                    SessionRevokeReason.USER_LOGOUT, 1L);
            return null;
        });
        var original = attempts.poll(40, TimeUnit.SECONDS);
        assertNotNull(original, "expected an audit delivery");
        assertEquals(1, field(original, "lease_fence"));
        var expiry = jdbc.queryForObject("SELECT lease_until FROM auth_security_outbox WHERE id=?", java.time.LocalDateTime.class, original.event);
        if (!crash) switchTestPrimaryIfRequested();
        if (crash) {
            assertEquals(mixed ? 0 : 1, jdbc.queryForObject("SELECT COUNT(*) FROM test_audit_receipts WHERE event_id=?", Integer.class, original.event));
            var owner = processes.get(original.node);
            owner.destroyForcibly();
            assertTrue(owner.waitFor(10, TimeUnit.SECONDS));
            original.reply.countDown();
            ledger.transaction(tx -> {
                for (int i = 0; i < 12; i++)
                    assertTrue(tx.insert(LedgerTable.OUTBOX, new LedgerEntry("identity-" + i, 0, null, "missing-session",
                            Map.of(LedgerField.ROOT_ID, "root", LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue(),
                                    LedgerField.ATTEMPTS, "0", LedgerField.LEASE_FENCE, "0", LedgerField.AVAILABLE_AT, tx.now().toString()))));
                return null;
            });
            try {
                waitFor(() -> jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_outbox WHERE outbox_channel='SECURITY' AND status='DONE'",
                        Integer.class) == 12, 35);
            } finally {
                System.out.println("outbox-identity " + jdbc.queryForList("SELECT status, attempts, COUNT(*) AS tasks FROM auth_security_outbox"
                        + " WHERE outbox_channel='SECURITY' GROUP BY status, attempts"));
            }
        }
        var takeover = attempts.poll(65, TimeUnit.SECONDS);
        assertNotNull(takeover, "expected redelivery after lease expiry");
        assertEquals(original.event, takeover.event);
        assertNotEquals(original.node, takeover.node);
        assertEquals(2, field(takeover, "lease_fence"));
        assertEquals(2, field(takeover, "attempts"));
        // updated_at 是领取事务写入的数据库 UTC 时间，两端共用一个时钟。
        long claimLag = jdbc.queryForObject("SELECT TIMESTAMPDIFF(MICROSECOND, ?, updated_at) FROM auth_security_outbox WHERE id=?",
                Long.class, expiry, takeover.event) / 1000;
        assertTrue(claimLag >= 0 && claimLag <= 31_000);
        if (!crash) {
            original.reply.countDown();
            waitFor(() -> claims(original.node) >= 1, 8);
            assertEquals(2, field(original, "version"));
            assertEquals("RUNNING", jdbc.queryForObject("SELECT status FROM auth_security_outbox WHERE id=?", String.class, original.event));
        }
        takeover.reply.countDown();
        waitFor(() -> field(takeover, "version") == 3, 10);
        assertEquals("DONE", jdbc.queryForObject("SELECT status FROM auth_security_outbox WHERE id=?", String.class, takeover.event));
        long finishLag = jdbc.queryForObject("SELECT TIMESTAMPDIFF(MICROSECOND, ?, updated_at) FROM auth_security_outbox WHERE id=?",
                Long.class, expiry, takeover.event) / 1000;
        printSuccessorWaits(takeover.node, expiry);
        System.out.printf("outbox-failover crash=%s owner=%d successor=%d expiredToClaimMs=%d expiredToDoneMs=%d%n",
                crash, original.node, takeover.node, claimLag, finishLag);
    }

    // 只输出接管者到期前后的等待决定。JVM 与 MySQL 时钟可能有偏差，验收时延仍以库内时间为准。
    private void printSuccessorWaits(int node, java.time.LocalDateTime expiry) throws java.io.IOException {
        var waits = java.util.regex.Pattern.compile("^(\\S+) .*outbox wait, queue=AUDIT, signalled=(true|false), "
                + "unclaimedDue=(true|false), delayMs=([0-9]+)$");
        var file = temp.resolve("node-" + node).resolve("auth.log");
        try (var lines = Files.lines(file)) {
            lines.map(waits::matcher).filter(java.util.regex.Matcher::matches).forEach(match -> {
                long relative = Duration.between(expiry, java.time.LocalDateTime.parse(match.group(1))).toMillis();
                long delay = Long.parseLong(match.group(4));
                if (relative + delay >= -500 && relative < 5000) {
                    System.out.printf("outbox-wait node=%d relativeMs=%d signalled=%s unclaimedDue=%s delayMs=%d%n",
                            node, relative, match.group(2), match.group(3), delay);
                }
            });
        }
    }

    private void switchTestPrimaryIfRequested() throws Exception {
        String group = System.getenv("LEDGER_TEST_OUTBOX_SWITCH_GROUP");
        if (group == null || group.isBlank()) return;
        assertEquals("group-replication", System.getenv("LEDGER_TEST_OUTBOX_STORAGE_MODE"));
        assertEquals(group, jdbc.queryForObject("SELECT @@group_replication_group_name", String.class));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM performance_schema.replication_group_members WHERE member_state='ONLINE'", Integer.class));
        String next = jdbc.queryForObject("SELECT member_id FROM performance_schema.replication_group_members"
                + " WHERE member_role='SECONDARY' AND member_state='ONLINE' ORDER BY member_host LIMIT 1", String.class);
        long begin = System.nanoTime();
        try {
            jdbc.queryForObject("SELECT group_replication_set_as_primary(?)", String.class, next);
        } catch (org.springframework.dao.DataAccessException changingRoute) {
            // 原连接可能随选主断开，重连读回目标主成员确认结果。
        }
        waitFor(() -> {
            try { return next.equals(jdbc.queryForObject("SELECT @@server_uuid", String.class)); }
            catch (org.springframework.dao.DataAccessException switching) { return false; }
        }, 20);
        System.out.printf("outbox-router newPrimaryConfirmedMs=%d%n", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin));
    }

    private long field(Call call, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM auth_security_outbox WHERE id=?", Long.class, call.event);
    }

    private URI start(int node, ExecutorService handlers) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receivers.add(server);
        server.setExecutor(handlers);
        server.createContext("/inner/security/event/report", exchange -> {
            try (exchange) {
                var event = mapper.readTree(exchange.getRequestBody()).required("eventId").asText();
                boolean interruptedBeforeAdmission = interruptAdmission.getAndSet(false);
                if (!interruptedBeforeAdmission)
                    jdbc.update("INSERT INTO test_audit_receipts VALUES (?,1) ON DUPLICATE KEY UPDATE deliveries=deliveries+1", event);
                var call = new Call(node, event, new CountDownLatch(1));
                attempts.add(call);
                if (!call.reply.await(100, TimeUnit.SECONDS) || interruptedBeforeAdmission) return;
                byte[] body = "{\"code\":\"S0200\",\"message\":\"Success\",\"success\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException closing) { Thread.currentThread().interrupt(); }
        });
        server.start();
        Path dir = Files.createDirectory(temp.resolve("node-" + node));
        Path logging = dir.resolve("logback.xml");
        Files.writeString(logging, """
                <configuration><appender name="console" class="ch.qos.logback.core.ConsoleAppender">
                <encoder><pattern>%d{yyyy-MM-dd'T'HH:mm:ss.SSS,UTC} %level %logger{32} %msg%n</pattern></encoder></appender>
                <logger name="com.ingot.cloud.auth.ledger.LedgerOutboxScheduler" level="DEBUG"/>
                <root level="INFO"><appender-ref ref="console"/></root></configuration>
                """);
        String audit = "http://127.0.0.1:" + server.getAddress().getPort();
        Path config = Path.of("../../../nacos/DEV_GROUP").toAbsolutePath().normalize();
        String imports = String.join(",", List.of("in-common.yml", "in-database.yml", "in-service-auth.yml").stream()
                .map(file -> config.resolve(file).toUri().toString()).toList());
        int management;
        try (var socket = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) { management = socket.getLocalPort(); }
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                "-Xmx320m", "-XX:ActiveProcessorCount=2", "-Duser.home=" + dir, "-jar", System.getenv("LEDGER_TEST_AUTH_JAR"),
                "--logging.config=" + logging.toUri(), "--spring.profiles.active=outbox-it", "--spring.config.import=" + imports,
                "--spring.cloud.nacos.config.enabled=false", "--spring.cloud.nacos.discovery.enabled=false",
                "--spring.cloud.discovery.enabled=false", "--spring.cloud.sentinel.enabled=false",
                "--spring.cloud.nacos.config.import-check.enabled=false", "--server.address=127.0.0.1", "--server.port=0",
                "--management.server.port=" + management, "--management.endpoint.health.probes.enabled=true", "--management.endpoints.web.exposure.include=health,metrics",
                "--spring.datasource.url=" + dataSource.getUrl(), "--ingot.security.ledger.incarnation=" + INCARNATION,
                "--ingot.security.ledger.storage-mode=" + System.getenv().getOrDefault("LEDGER_TEST_OUTBOX_STORAGE_MODE", "standalone"),
                "--ingot.security.ledger.current-key-id=test", "--ingot.security.ledger.encryption-keys.test=" + fixtureKey(1),
                "--ingot.security.mutation-peer.base-url=" + audit, "--ingot.security.event.enabled=true",
                "--spring.cloud.openfeign.client.config.RemoteSecurityEventService.url=" + audit,
                "--spring.cloud.openfeign.client.config.RemoteSecurityEventService.readTimeout=100000",
                "--logging.level.com.ingot=INFO", "--management.health.diskspace.enabled=false");
        var env = process.environment();
        env.clear();
        // 本用例只启动回环审计接收端，不连接独立文件入口。
        env.put("FC1_ENABLED", "false");
        env.put("MYSQL_USERNAME", "root");
        env.put("MYSQL_PASSWORD", Objects.toString(System.getenv("LEDGER_TEST_JDBC_PASSWORD"), ""));
        env.put("REDIS_HOST", "127.0.0.1");
        env.put("REDIS_PORT", System.getenv("LEDGER_TEST_REDIS_PORT"));
        env.put("REDIS_PASSWORD", "");
        // 当前写入使用 test，旧 v1 不能与它共用同一把密钥。
        env.put("AUTH_LEDGER_ENCRYPTION_KEY_V1", fixtureKey(3));
        env.put("AUTH_LEDGER_INDEX_KEY", fixtureKey(2));
        env.putAll(peerKeys);
        env.put("AUTH_LEDGER_ADAPTIVE_OUTBOX", "true");
        boolean legacyNode = node == 0 && mixed;
        env.put("AUTH_LEDGER_CLUSTER_OUTBOX", Boolean.toString(!legacyNode));
        env.put("MYBATIS_SHOW_SQL", "false");
        env.put("DB_POOL_INITIAL_SIZE", "1");
        env.put("DB_POOL_MIN_IDLE", "1");
        processes.add(process.directory(dir.toFile()).redirectErrorStream(true).redirectOutput(dir.resolve("auth.log").toFile()).start());
        return URI.create("http://127.0.0.1:" + management + "/actuator/health/readiness");
    }

    private String fixtureKey(int value) {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) value);
        return Base64.getEncoder().encodeToString(key);
    }

    private double claims(int node) {
        return count(health.get(node).resolve("/actuator/metrics/ingot.auth.outbox.claimed?tag=queue:AUDIT"));
    }

    private double count(URI metric) {
        try {
            var response = client.send(HttpRequest.newBuilder(metric).timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.ofString());
            return mapper.readTree(response.body()).path("measurements").path(0).path("value").asDouble();
        } catch (java.io.IOException unavailable) { return 0; }
        catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return 0; }
    }

    private boolean ready(URI uri) {
        try {
            var response = client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 && "UP".equals(mapper.readTree(response.body()).path("status").asText());
        } catch (java.io.IOException unavailable) { return false; }
        catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return false; }
    }

    private void waitFor(BooleanSupplier condition, int seconds) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < until, "timed out waiting for Auth");
            Thread.sleep(50);
        }
    }
}
