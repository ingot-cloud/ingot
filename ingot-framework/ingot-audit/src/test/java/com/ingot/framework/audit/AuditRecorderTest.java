package com.ingot.framework.audit;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证声明、变更快照、字段保护、同步存储与游标边界。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class AuditRecorderTest {
    /**
     * <p>验证业务枚举可补充字段声明。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    private enum Field { SCOPE }

    /**
     * <p>模拟业务模块声明的审计来源。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    @InAudit(source = "test", fields = {"name", "count", "access_token", "previewId"}, fieldEnums = Field.class)
    private static class Source {
    }

    private static final AuditRecorder AUDIT = AuditRecorder.forType(Source.class);
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private static AuditEvent.AuditEventBuilder event() {
        return AuditEvent.builder().id("42").actorId("member").tenantId("tenant").targetType("document")
                .targetId("10").action("UPDATE").result("COMMITTED").occurredAt(Instant.EPOCH)
                .traceId("request").reason("private reason");
    }

    @Test
    void appliesDeclarationEvenWhenCallerProvidesRawSnapshots() {
        var raw = JSON.objectNode().put("unknown", "secret").put("access_token", "secret")
                .put("previewId", "secret").put("name", "public");
        raw.putArray("SCOPE").addObject().put("clientSecret", "secret").put("passwordHash", "secret")
                .put("api-key", "secret").put("id", 1);
        var changes = new AuditChanges(JSON.objectNode(), raw);
        raw.removeAll();
        var written = new AtomicReference<AuditEvent>();
        AUDIT.record(event().source("spoof"), changes, entry -> {
            written.set(entry);
            return 1;
        });
        var entry = written.get();
        assertEquals("test", entry.source());
        assertEquals("member", entry.actorId());
        assertEquals("tenant", entry.tenantId());
        assertEquals("10", entry.targetId());
        assertEquals("request", entry.traceId());
        var after = entry.changes().after();
        assertEquals(2, after.size());
        assertEquals(1, after.at("/SCOPE/0").size());
        assertEquals(1, after.at("/SCOPE/0/id").intValue());
        after.removeAll();
        assertEquals("public", entry.changes().after().get("name").textValue());
        assertFalse(event().toString().contains("private reason"));
        assertFalse(entry.toString().contains("private reason"));
        assertFalse(entry.changes().toString().contains("public"));
    }

    @Test
    void computesOnlyVisibleDifferencesIncludingAddsAndClears() {
        var before = JSON.objectNode().put("name", "old");
        before.putObject("SCOPE").put("password", "old");
        var after = JSON.objectNode().put("count", 3).putNull("name").put("other", "value");
        after.putObject("SCOPE").put("password", "new");
        var diff = AUDIT.diff(before, after);
        assertEquals(JSON.objectNode().put("name", "old").putNull("count"), diff.before());
        assertEquals(JSON.objectNode().putNull("name").put("count", 3), diff.after());
        assertEquals(AuditChanges.EMPTY, AUDIT.diff(null, JSON.objectNode().putNull("count")));
    }

    @Test
    void failsClosedOnMissingMetadataInvalidValueOrUnexpectedWriteCount() {
        assertThrows(IllegalArgumentException.class, () -> AuditRecorder.forType(Object.class));
        assertThrows(IllegalArgumentException.class, () -> AUDIT.project(JSON.objectNode().put("name", new byte[]{1})));
        assertThrows(IllegalArgumentException.class, () -> AUDIT.record(event().actorId(" "), AuditChanges.EMPTY,
                entry -> fail("缺少身份时不得落库")));
        for (int rows : List.of(0, 2)) {
            assertThrows(IllegalStateException.class, () -> AUDIT.record(event(), AuditChanges.EMPTY, entry -> rows));
        }
        var failure = new IllegalStateException("写入失败");
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> AUDIT.record(event(), AuditChanges.EMPTY, entry -> { throw failure; })));
    }

    @Test
    void cursorPointsToLastReturnedRowAndNeverToProbe() {
        AuditQuery<String> query = size -> {
            assertEquals(3, size);
            return List.of("3", "2", "1");
        };
        var page = query.page(2, id -> "next-" + id);
        assertTrue(page.hasMore());
        assertEquals("next-2", page.nextCursor());
        assertEquals(List.of("3", "2"), page.items());
        AuditQuery<String> last = size -> List.of("1");
        assertFalse(last.page(1, id -> fail("末页不应生成游标")).hasMore());
        assertThrows(IllegalArgumentException.class, () -> query.page(0, id -> id));
        assertThrows(IllegalArgumentException.class, () -> query.page(AuditQuery.MAX_LIMIT + 1, id -> id));
    }
}
