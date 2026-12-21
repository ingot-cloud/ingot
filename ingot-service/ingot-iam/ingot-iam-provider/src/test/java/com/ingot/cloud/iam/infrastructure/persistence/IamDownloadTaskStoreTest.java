package com.ingot.cloud.iam.infrastructure.persistence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import com.ingot.framework.commons.model.download.DownloadTaskStatus;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.file.Artifact;
import com.ingot.framework.download.DownloadFailures;
import com.ingot.framework.download.DownloadOwner;
import com.ingot.framework.download.DownloadTaskRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>验证下载任务按域、租户与成员隔离，状态更新带前置状态，清理只作用于对应状态。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class IamDownloadTaskStoreTest {
    private static final DownloadOwner OWNER = new DownloadOwner(AuthorizationDomain.TENANT, 10L, 101L);
    private static final DownloadOwner OTHER_MEMBER = new DownloadOwner(AuthorizationDomain.TENANT, 10L, 102L);
    private static final DownloadOwner OTHER_TENANT = new DownloadOwner(AuthorizationDomain.TENANT, 11L, 101L);
    private static final Instant NOW = Instant.parse("2026-10-21T01:00:00Z");

    private DriverManagerDataSource source;
    private IamDownloadTaskStore store;

    @BeforeEach
    void database() {
        source = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new JdbcTemplate(source).execute("""
                CREATE TABLE iam_download_task(id BIGINT PRIMARY KEY, domain VARCHAR(16), tenant_id BIGINT,
                  actor_member_id BIGINT, source VARCHAR(64), title VARCHAR(128), status VARCHAR(16),
                  filename VARCHAR(255), content_type VARCHAR(128), file_size BIGINT, operation_id VARCHAR(36),task_version BIGINT,upload_id VARCHAR(36),ref_id VARCHAR(512),
                  failure_reason VARCHAR(255), created_at TIMESTAMP, started_at TIMESTAMP, completed_at TIMESTAMP,
                  expires_at TIMESTAMP)
                """);
        AtomicLong ids = new AtomicLong(100);
        store = IamMybatisTestAccess.downloads(source, ids::incrementAndGet);
    }

    @Test
    void ownerFilterIsolatesMemberTenantAndOrdersNewestFirst() {
        long first = insert(OWNER, NOW);
        long second = insert(OWNER, NOW.plusSeconds(60));
        insert(OTHER_MEMBER, NOW);
        insert(OTHER_TENANT, NOW);

        assertEquals(2, store.count(OWNER));
        assertEquals(List.of(second, first), store.page(OWNER, 0, 20).stream().map(DownloadTaskRecord::id).toList());
        assertEquals(List.of(first), store.page(OWNER, 1, 1).stream().map(DownloadTaskRecord::id).toList());
        assertNull(store.find(OTHER_MEMBER, first));
        assertNull(store.find(OTHER_TENANT, first));
        assertEquals(OWNER, store.find(OWNER, first).owner());
    }

    @Test
    void statusTransitionsRequireExpectedState() {
        long id = insert(OWNER, NOW);

        assertFalse(store.markSucceeded(id, "a.xlsx", "x", 3, "b/o", NOW));
        assertTrue(store.markRunning(id, NOW));
        assertFalse(store.markRunning(id, NOW));
        assertTrue(store.markSucceeded(id, "a.xlsx", "x", 3, "b/o", NOW));
        assertFalse(store.markFailed(id, DownloadFailures.STORE, NOW));

        DownloadTaskRecord row = store.find(OWNER, id);
        assertEquals(DownloadTaskStatus.SUCCEEDED, row.status());
        assertEquals("b/o", row.refId());
        assertEquals(3L, row.fileSize());
        assertEquals(NOW, row.completedAt());
    }

    @Test
    void cancelAndCommitShareTheTaskVersionAndDoNotOverwriteEachOther() {
        var db = new JdbcTemplate(source);
        var tx = new org.springframework.jdbc.datasource.DataSourceTransactionManager(source);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var key = java.util.Base64.getEncoder().encodeToString(new byte[32]);
        try (var artifacts = new IamDownloadArtifacts(db, store, null, tx, mapper, key)) {
            for (boolean commitFirst : List.of(true, false)) {
                long id = insert(OWNER, NOW);
                assertTrue(store.markRunning(id, NOW));
                String task = Long.toString(id);
                String operation = db.queryForObject("SELECT operation_id FROM iam_download_task WHERE id=?", String.class, id);
                String upload = UUID.randomUUID().toString();
                db.update("UPDATE iam_download_task SET upload_id=? WHERE id=?", upload, id);
                var probe = new Artifact.Probe(operation, task, upload, "CANCEL");
                assertEquals("UNKNOWN", artifacts.resolve(new Artifact.Probe(operation, task,
                        UUID.randomUUID().toString(), "CANCEL")).state());
                assertEquals("PENDING", artifacts.resolve(new Artifact.Probe(operation, task, upload, "QUERY")).state());
                String ref = UUID.randomUUID().toString();
                if (commitFirst) assertTrue(store.markSucceeded(id, "a.xlsx", Artifact.TYPE, 3, ref, NOW));
                var resolution = artifacts.resolve(probe);
                assertEquals(commitFirst ? "COMMITTED" : "CANCELLED", resolution.state());
                assertEquals(3L, resolution.taskVersion());
                assertEquals(commitFirst ? ref : null, resolution.refId());
                assertFalse(store.markSucceeded(id, "late.xlsx", Artifact.TYPE, 3, ref, NOW));
                assertFalse(store.markFailed(id, DownloadFailures.STORE, NOW));
                assertEquals(resolution, artifacts.resolve(probe));
            }
        }
    }

    @Test
    void cleanupTouchesOnlyMatchingStates() {
        long expired = insert(OWNER, NOW.minusSeconds(3600));
        store.markRunning(expired, NOW.minusSeconds(2));
        assertFalse(store.markSucceeded(expired,"a.xlsx","x",1,"late",NOW));
        assertTrue(store.markSucceeded(expired,"a.xlsx","x",1,"b/o",NOW.minusSeconds(1)));
        long stale = insert(OWNER, NOW.minusSeconds(7200));
        long fresh = insert(OWNER, NOW);

        assertEquals(List.of(expired), store.listExpired(NOW.plusSeconds(7200), 10).stream()
                .map(DownloadTaskRecord::id).toList());
        assertTrue(store.markExpired(expired));
        assertNull(store.find(OWNER, expired).refId());
        assertEquals(1, store.failStale(NOW.minusSeconds(60), DownloadFailures.STALE, NOW));
        assertEquals(DownloadTaskStatus.FAILED, store.find(OWNER, stale).status());
        assertEquals(DownloadTaskStatus.PENDING, store.find(OWNER, fresh).status());
        assertEquals(2, store.purge(NOW.minusSeconds(60)));
        assertEquals(1, store.count(OWNER));
    }

    private long insert(DownloadOwner owner, Instant createdAt) {
        long id = store.nextId();
        store.insert(new DownloadTaskRecord(id, owner, "iam.member-workbook", "成员导出", DownloadTaskStatus.PENDING,
                null, null, null, null, null, createdAt, null, null, createdAt.plusSeconds(3600)));
        return id;
    }
}
