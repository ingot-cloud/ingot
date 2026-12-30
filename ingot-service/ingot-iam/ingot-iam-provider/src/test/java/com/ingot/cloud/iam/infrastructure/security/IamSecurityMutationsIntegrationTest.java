package com.ingot.cloud.iam.infrastructure.security;

import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties;
import com.ingot.framework.commons.model.security.LedgerStorageMode;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import com.ingot.cloud.iam.infrastructure.persistence.AccountCredentialRepository;
import com.ingot.framework.commons.model.security.*;
import com.ingot.framework.security.oauth2.server.authorization.SecurityMutationTransport;
import com.ingot.framework.tenant.TenantContextHolder;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * <p>真实MySQL验证IAM本地业务与终态同事务、过期栅栏及提交/回滚不确定性。</p>
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named="LEDGER_TEST_JDBC_URL", matches=".+/ingot_ledger_test.*")
class IamSecurityMutationsIntegrationTest {
    private JdbcTemplate admin, jdbc;
    private String database;
    private IamSecurityMutations mutations;
    private SecurityMutationTransport peer;
    private AccountCredentialRepository accounts;
    @BeforeEach void database() {
        String url = System.getenv("LEDGER_TEST_JDBC_URL"), password = System.getenv("LEDGER_TEST_JDBC_PASSWORD");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, "root", password));
        database = "ingot_mutation_it_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE " + database);
        var source = new DriverManagerDataSource(url.replace("/ingot_ledger_test", "/" + database), "root", password);
        jdbc = new JdbcTemplate(source);
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.isDirectory(root.resolve("databases/iam"))) root = root.getParent();
        assertNotNull(root);
        var migration = new ResourceDatabasePopulator(new FileSystemResource(root.resolve("databases/iam/migrations/039_security_mutation_result.sql")));
        migration.execute(source); migration.execute(source);
        new ResourceDatabasePopulator(new FileSystemResource(root.resolve(
                "databases/iam/migrations/047_security_retention.sql"))).execute(source);
        new ResourceDatabasePopulator(new org.springframework.core.io.ClassPathResource(
                "sql/ingot-security-account-adapter/schema.sql")).execute(source);
        jdbc.execute("CREATE TABLE fixture_business(id BIGINT PRIMARY KEY,value BIGINT NOT NULL)");
        jdbc.update("INSERT INTO fixture_business VALUES (1,0)");
        peer = mock(SecurityMutationTransport.class); accounts = mock(AccountCredentialRepository.class);
        when(accounts.findById(1L)).thenReturn(Optional.of(new AccountCredentialRepository.AccountCredentials(1L,
                "account", "not-a-real-credential", null, null, true, false, null, null, 0L, null, null)));
        mutations = new IamSecurityMutations(jdbc, new DataSourceTransactionManager(source), peer, accounts, new IamMutationStorageGuard(jdbc, LedgerStorageMode.STANDALONE));
        TenantContextHolder.set(2L);
    }
    @AfterEach void cleanup() { TenantContextHolder.clear(); if (admin != null && database != null) admin.execute("DROP DATABASE " + database); }
    @Test void authBlockRunsOutsideLocalTransactionAndCommitSharesBusinessTransaction() {
        doAnswer(call -> { assertFalse(TransactionSynchronizationManager.isActualTransactionActive()); return null; }).when(peer).block(any());
        assertEquals(7, mutations.execute(1L, UserTypeEnum.ADMIN, SecurityMutationType.PASSWORD_CHANGE, () -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            jdbc.update("UPDATE fixture_business SET value=7 WHERE id=1"); return 7;
        }));
        assertEquals(7, value()); assertEquals("COMMITTED", jdbc.queryForObject("SELECT status FROM iam_security_mutation", String.class));
        verify(peer).block(any());
    }
    @Test void blockFailureNeverWritesBusinessAndResultIsDurableRollback() {
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("lost block reply")).when(peer).block(any());
        assertThrows(RuntimeException.class, () -> mutations.execute(1L, UserTypeEnum.ADMIN, SecurityMutationType.LOCK,
                () -> { jdbc.update("UPDATE fixture_business SET value=9"); return null; }));
        assertEquals(0, value()); assertEquals("ROLLED_BACK", jdbc.queryForObject("SELECT status FROM iam_security_mutation", String.class));
    }
    @Test void businessRollbackCannotLeaveCommittedResultOrPermitLateWorker() {
        var request = prepare();
        assertThrows(IllegalArgumentException.class, () -> mutations.apply(request, 1, () -> {
            jdbc.update("UPDATE fixture_business SET value=9"); throw new IllegalArgumentException("fixture rollback");
        }));
        assertEquals(0, value()); assertEquals(SecurityMutationStatus.PREPARED, mutations.result(request).status());
        mutations.rollback(request);
        assertEquals(SecurityMutationStatus.ROLLED_BACK, mutations.result(request).status());
        assertThrows(RuntimeException.class, () -> mutations.apply(request, 1, () -> { fail("late worker wrote"); return null; }));
    }
    @Test void expiredPreparedIntentIsFencedAndUnknownResultDoesNotPretendRollback() {
        var request = prepare();
        jdbc.update("UPDATE iam_security_mutation SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=?", request.id());
        mutations.reconcile();
        assertEquals(SecurityMutationStatus.ROLLED_BACK, mutations.result(request).status());
        assertEquals(2, mutations.result(request).fence());
        assertThrows(RuntimeException.class, () -> mutations.apply(request, 1, () -> { fail("expired worker wrote"); return null; }));
        var unknown = new SecurityMutationRequest(UUID.randomUUID().toString(), 1L, UserTypeEnum.ADMIN, 2L, 0L, request.type(), request.requestDigest(), request.deadline());
        assertThrows(RuntimeException.class, () -> mutations.result(unknown));
    }
    @Test void expiryWorkerWaitsForInflightBusinessCommitAndCannotOverwriteTerminal() throws Exception {
        var request = prepare();
        jdbc.update("UPDATE iam_security_mutation SET lease_until=UTC_TIMESTAMP(6)+INTERVAL 1 SECOND WHERE id=?", request.id());
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var business = pool.submit(() -> mutations.apply(request, 1, () -> {
                jdbc.update("UPDATE fixture_business SET value=8"); entered.countDown();
                try { assertTrue(release.await(10, TimeUnit.SECONDS)); } catch (InterruptedException e) { throw new RuntimeException(e); }
                return null;
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS)); Thread.sleep(1100);
            var reconcile = pool.submit(mutations::reconcile); Thread.sleep(100);
            assertFalse(reconcile.isDone()); release.countDown(); business.get(10, TimeUnit.SECONDS); reconcile.get(10, TimeUnit.SECONDS);
        } finally { release.countDown(); }
        assertEquals(8, value()); assertEquals(SecurityMutationStatus.COMMITTED, mutations.result(request).status());
        mutations.rollback(request); assertEquals(SecurityMutationStatus.COMMITTED, mutations.result(request).status());
        assertThrows(RuntimeException.class, () -> mutations.apply(request, 1, () -> { fail("terminal worker wrote twice"); return null; }));
    }
    private SecurityMutationRequest prepare() { return mutations.prepare(1L, UserTypeEnum.ADMIN, 2L, 0L, SecurityMutationType.PASSWORD_CHANGE); }
    private int value() { return jdbc.queryForObject("SELECT value FROM fixture_business WHERE id=1", Integer.class); }

    @Test void confirmationIsStableOnlyForOriginalTerminalAndNoPendingAccountReference() {
        var request = prepare();
        var settings = new SecurityRetentionProperties();
        settings.setConfirmationEnabled(true);
        settings.setAuthIncarnation("ledger-A");
        settings.setMutationDays(105);
        var retention = retention(settings);
        var at = Instant.now().minusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        var proof = new SecurityMutationConfirmation(request, 1, SecurityMutationStatus.COMMITTED, "ledger-A", at, 90);
        assertThrows(RuntimeException.class, () -> retention.confirm(proof));
        mutations.apply(request, 1, () -> 1);
        assertThrows(RuntimeException.class, () -> retention.confirm(new SecurityMutationConfirmation(
                request, 1, proof.status(), "ledger-B", at, 90)));
        assertThrows(RuntimeException.class, () -> retention.confirm(new SecurityMutationConfirmation(
                request, 2, proof.status(), "ledger-A", at, 90)));
        assertThrows(RuntimeException.class, () -> retention.confirm(new SecurityMutationConfirmation(
                request, 1, SecurityMutationStatus.ROLLED_BACK, "ledger-A", at, 90)));
        jdbc.update("INSERT INTO fw_security_account_lock_state(user_id,pending_auto_lock_id) VALUES (1,?)", request.id());
        assertThrows(RuntimeException.class, () -> retention.confirm(proof));
        assertNull(jdbc.queryForObject("SELECT auth_retain_until FROM iam_security_mutation", LocalDateTime.class));
        jdbc.update("UPDATE fw_security_account_lock_state SET pending_auto_lock_id=NULL");
        var receipt = retention.confirm(proof);
        assertEquals(proof.floor(105), receipt.retainUntil());
        settings.setMutationDays(90);
        assertEquals(receipt, retention(settings).confirm(proof));
        var raised = new SecurityMutationConfirmation(request, 1, proof.status(), "ledger-A", at, 110);
        assertEquals(proof.floor(110), retention(settings).confirm(raised).retainUntil());
        settings.setMutationDays(110);
        assertEquals(proof.floor(110), retention.confirm(proof).retainUntil());
        assertEquals(SecurityMutationStatus.COMMITTED, mutations.result(request).status());
    }

    @Test void defaultRetentionProtectsYearOldReceiptsAndAnIncreaseUsesTheOriginalAnchor() {
        var request = prepare();
        mutations.rollback(request);
        var settings = new SecurityRetentionProperties();
        settings.setAuthIncarnation("ledger-A");
        settings.setProofWritesEnabled(true);
        settings.setConfirmationEnabled(true);
        var proof = new SecurityMutationConfirmation(request, 2, SecurityMutationStatus.ROLLED_BACK, "ledger-A",
                Instant.now().minusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MICROS), 90);
        retention(settings).confirm(proof);
        jdbc.update("UPDATE iam_security_mutation SET auth_retain_until=UTC_TIMESTAMP(6)-INTERVAL 276 DAY,"
                + "updated_at=UTC_TIMESTAMP(6)-INTERVAL 366 DAY,deadline=UTC_TIMESTAMP(6)-INTERVAL 367 DAY");
        retention(settings).clean();
        assertEquals(1, count());
        jdbc.update("UPDATE iam_security_mutation SET auth_retain_until=UTC_TIMESTAMP(6)-INTERVAL 2 DAY,"
                + "updated_at=UTC_TIMESTAMP(6)-INTERVAL 92 DAY,deadline=UTC_TIMESTAMP(6)-INTERVAL 93 DAY");
        settings.setMutationDays(110);
        settings.setMode(SecurityRetentionProperties.Mode.ENFORCE);
        settings.setCutoverAt(Instant.now());
        settings.setEnabled(Set.of(SecurityRetentionProperties.Kind.MUTATION));
        settings.afterPropertiesSet();
        retention(settings).clean();
        settings.setMutationDays(90);
        retention(settings).clean();
        assertFalse(settings.paused());
        assertEquals(110, jdbc.queryForObject("SELECT TIMESTAMPDIFF(DAY,updated_at,auth_retain_until) "
                + "FROM iam_security_mutation", Integer.class));
    }

    @Test void cleanupRequiresPriorConfirmationDeadlineFenceAndFreeReferenceAndRetryCannotRecreate() {
        var request = prepare();
        mutations.rollback(request);
        var settings = new SecurityRetentionProperties();
        settings.setAuthIncarnation("ledger-A");
        settings.setConfirmationEnabled(true);
        settings.setProofWritesEnabled(true);
        settings.setCutoverAt(Instant.now());
        settings.setEnabled(Set.of(SecurityRetentionProperties.Kind.MUTATION));
        var retention = retention(settings);
        var proof = new SecurityMutationConfirmation(request, 2, SecurityMutationStatus.ROLLED_BACK, "ledger-A",
                Instant.now().minusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MICROS), 90);
        retention.confirm(proof);
        settings.setMode(SecurityRetentionProperties.Mode.ENFORCE);
        retention.clean();
        assertEquals(1, count());
        jdbc.update("UPDATE iam_security_mutation SET auth_retain_until=UTC_TIMESTAMP(6)-INTERVAL 1 DAY,"
                + "updated_at=UTC_TIMESTAMP(6)-INTERVAL 92 DAY,deadline=UTC_TIMESTAMP(6)-INTERVAL 91 DAY");
        jdbc.update("INSERT INTO fw_security_account_lock_state(user_id,pending_auto_lock_id) VALUES (1,?)", request.id());
        retention.clean();
        assertEquals(1, count());
        jdbc.update("UPDATE fw_security_account_lock_state SET pending_auto_lock_id=NULL");
        settings.setMode(SecurityRetentionProperties.Mode.OBSERVE);
        retention.clean();
        assertEquals(1, count());
        settings.setMode(SecurityRetentionProperties.Mode.PAUSED);
        retention.clean();
        assertEquals(1, count());
        settings.setMode(SecurityRetentionProperties.Mode.ENFORCE);
        retention.clean();
        retention.clean();
        assertFalse(settings.paused());
        assertEquals(0, count());
        assertThrows(RuntimeException.class, () -> retention.confirm(proof));
        assertEquals(0, count());
    }

    private int count() { return jdbc.queryForObject("SELECT COUNT(*) FROM iam_security_mutation", Integer.class); }
    private IamMutationRetention retention(SecurityRetentionProperties settings) {
        return new IamMutationRetention(jdbc, mutations, new IamMutationStorageGuard(jdbc, LedgerStorageMode.STANDALONE),
                settings, new DataSourceTransactionManager(jdbc.getDataSource()));
    }
}
