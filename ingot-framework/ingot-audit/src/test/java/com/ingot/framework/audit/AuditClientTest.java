package com.ingot.framework.audit;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证显式关停、本地兼容及事务发件箱的失败重试。</p>
 * @author jy
 * @since 1.0.0
 */
class AuditClientTest {
    @Test
    void onlyCentralRequiresConfigurationAndOutbox() {
        var env = new MockEnvironment();
        assertEquals(AuditMode.LOCAL, AuditClient.create(env, null, AuditSource.FILE).mode());
        env.setProperty("ingot.audit.mode", "OFF");
        assertEquals(AuditMode.OFF, AuditClient.create(env, null, AuditSource.IAM).mode());
        env.setProperty("ingot.audit.mode", "CENTRAL");
        assertThrows(IllegalStateException.class, () -> AuditClient.create(env, null, AuditSource.IAM));
    }

    @Test
    void rollbackDoesNotPublishAndOnlyConfirmedBatchesAreDeleted() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:outbox;MODE=MySQL;DB_CLOSE_DELAY=-1");
        var db = new JdbcTemplate(ds);
        db.execute("""
                CREATE TABLE fw_audit_outbox(event_id VARCHAR(64) PRIMARY KEY, payload TEXT,
                     created_at BIGINT, retry_at BIGINT, attempts INT DEFAULT 0)
                """);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        var accept = new AtomicBoolean();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var key = "i".repeat(32);
        server.createContext("/internal/audits/IAM/batch", exchange -> {
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                boolean valid = key.equals(exchange.getRequestHeaders().getFirst(AuditClient.KEY_HEADER))
                        && body.contains("\"id\":\"42\"");
                exchange.sendResponseHeaders(valid && accept.get() ? 200 : 503, 1);
                exchange.getResponseBody().write('1');
            }
        });
        server.start();
        try {
            var env = new MockEnvironment().withProperty("ingot.audit.mode", "CENTRAL")
                    .withProperty("ingot.audit.endpoint", "http://127.0.0.1:" + server.getAddress().getPort())
                    .withProperty("AUDIT_IAM_KEY", key);
            var client = AuditClient.create(env, db, AuditSource.IAM);
            var event = new AuditDocument("42", "PLATFORM", null, "1", "role", "3", "UPDATE",
                    "COMMITTED", null, 11000001L, Map.of());
            assertThrows(IllegalStateException.class, () -> client.enqueue(event));
            tx.executeWithoutResult(status -> {
                client.enqueue(event);
                status.setRollbackOnly();
            });
            assertEquals(0, client.deliver());
            tx.executeWithoutResult(status -> client.enqueue(event));
            assertThrows(AuditUnavailable.class, client::deliver);
            assertEquals(1, db.queryForObject("SELECT attempts FROM fw_audit_outbox", Integer.class));
            assertEquals(0, client.deliver());
            db.update("UPDATE fw_audit_outbox SET retry_at=0");
            accept.set(true);
            assertEquals(1, client.deliver());
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM fw_audit_outbox", Integer.class));
        } finally {
            server.stop(0);
        }
    }
}
