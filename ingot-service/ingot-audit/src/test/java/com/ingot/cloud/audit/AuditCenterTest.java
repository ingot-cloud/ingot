package com.ingot.cloud.audit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.ingot.framework.audit.AuditDocument;
import com.ingot.framework.audit.AuditSearch;
import com.ingot.framework.audit.AuditSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证中心库幂等、来源隔离、同刻分页、租户范围及归档期起点。</p>
 * @author jy
 * @since 1.0.0
 */
class AuditCenterTest {
    private static AuditDocument event(String id, String tenant) {
        return new AuditDocument(id, tenant == null ? "PLATFORM" : "TENANT", tenant, "1", "role", "3",
                "UPDATE", "COMMITTED", null, 1000001L, Map.of("account", "1"));
    }

    private static AuditSearch page(String tenant, String cursor) {
        return new AuditSearch(tenant == null ? "PLATFORM" : "TENANT", tenant, null, null, null, null,
                null, null, null, cursor == null ? null : 1000001L, cursor, 20, null);
    }

    private static AuditSearch files(boolean platform, String tenant) {
        return new AuditSearch("PLATFORM", null, null, null, null, null, null, null, null,
                null, null, 20, new AuditSearch.FileRange(platform, List.of(tenant)));
    }

    @Test
    void isolatedIdempotentStorageAndExpiry() throws Exception {
        var db = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:center;MODE=MySQL;DB_CLOSE_DELAY=-1"));
        var ddl = Files.readString(Path.of("../../databases/init/audit.sql"));
        db.execute(ddl.substring(0, ddl.indexOf(" ENGINE=")));
        var store = new MysqlAuditStore(db);
        var key = "i".repeat(32);
        var other = "f".repeat(32);
        var api = new AuditEndpoint(store, key, other);
        var source = AuditSource.IAM;
        var events = List.of(event("9", null), event("10", null), event("11", "2"));
        assertEquals(3, api.append(source, key, events));
        assertEquals(3, api.append(source, key, events));
        assertThrows(IllegalStateException.class, () -> api.append(source, key, List.of(event("10", "2"))));
        assertThrows(ResponseStatusException.class, () -> api.search(source, other, page(null, null)));
        var org = new AuditDocument("f", "PLATFORM", "2", "1", "file-object", "4", "UPLOAD",
                "COMMITTED", null, 1000L, Map.of());
        api.append(AuditSource.FILE, other, List.of(org));
        assertTrue(api.search(AuditSource.FILE, other, files(true, "3")).isEmpty());
        assertEquals(List.of(org), api.search(AuditSource.FILE, other, files(false, "2")));

        assertEquals(List.of(events.get(1), events.getFirst()), api.search(source, key, page(null, null)));
        assertEquals(List.of(events.getFirst()), api.search(source, key, page(null, "10")));
        assertTrue(api.search(source, key, page("3", null)).isEmpty());
        long day = Duration.ofDays(1).toMillis();
        store.maintain(source, "online", 1, 180, 500 * day);
        assertTrue(api.search(source, key, page(null, null)).isEmpty());
        assertEquals(3, api.append(source, key, events));
        store.maintain(source, "online", 1, 180, 679 * day);
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM audit_event WHERE source='IAM'", Integer.class));
        store.maintain(source, "online", 1, 180, 680 * day);
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM audit_event WHERE source='IAM'", Integer.class));
        assertEquals(List.of(events.getLast()), api.search(source, key, page("2", null)));
        var env = new org.springframework.mock.env.MockEnvironment()
                .withProperty("ingot.iam.tenant-audit-retention.enabled", "true");
        var expiry = new AuditExpiry(store, env);
        expiry.maintain();
        assertTrue(api.search(source, key, page("2", null)).isEmpty());
        assertEquals(1, db.update("UPDATE audit_event SET archived_at=1 WHERE category='tenant' AND archived_at IS NOT NULL"));
        expiry.maintain();
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM audit_event WHERE source='IAM'", Integer.class));
        assertEquals(List.of(org), api.search(AuditSource.FILE, other, files(false, "2")));
    }
}
