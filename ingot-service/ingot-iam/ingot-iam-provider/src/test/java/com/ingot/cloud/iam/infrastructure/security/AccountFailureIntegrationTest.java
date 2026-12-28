package com.ingot.cloud.iam.infrastructure.security;

import com.ingot.framework.security.account.domain.service.DeleteAccountUseCaseService;
import org.springframework.mock.web.MockHttpServletRequest;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.security.oauth2.server.authorization.SecurityMutationPeerProperties;
import com.ingot.cloud.iam.interfaces.inner.InnerCredentialGraceAPI;
import java.time.Instant;
import com.ingot.framework.security.credential.service.PasswordWindow;
import com.ingot.framework.commons.model.security.CredentialGrace;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamAccountMapper;
import com.ingot.cloud.iam.infrastructure.persistence.PasswordGraceRepository;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.ingot.framework.security.account.adapter.mapper.AccountLockStateMapper;
import com.ingot.framework.security.account.adapter.port.DefaultLockStatePortAdapter;
import com.ingot.framework.security.account.domain.ConfirmPasswordFailedException;
import com.ingot.framework.security.account.domain.model.*;
import com.ingot.framework.security.credential.model.CredentialScene;
import com.ingot.framework.security.credential.model.request.CredentialValidateRequest;
import com.ingot.framework.commons.error.BizException;
import com.ingot.cloud.iam.application.authorization.SensitiveConfirmationGuard;
import com.ingot.cloud.iam.domain.identity.ActiveIdentity;
import com.ingot.cloud.iam.application.shared.model.SensitiveConfirmation;
import com.ingot.cloud.iam.domain.shared.SensitiveConfirmationKind;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.cloud.iam.interfaces.inner.InnerLoginRecordAPI;
import com.ingot.cloud.iam.interfaces.http.SecurityMutationExceptionAdvice;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.ingot.framework.security.account.domain.port.inbound.*;
import com.ingot.framework.security.account.domain.port.outbound.*;
import com.ingot.framework.security.account.domain.service.*;
import com.ingot.framework.security.account.web.support.AuthContextSupport;
import com.ingot.framework.security.credential.data.mapper.*;
import com.ingot.framework.security.credential.data.service.*;
import com.ingot.framework.security.credential.policy.*;
import com.ingot.framework.security.credential.service.*;
import com.ingot.framework.security.credential.service.impl.DefaultCredentialSecurityService;
import com.ingot.framework.security.credential.validator.DefaultPasswordValidator;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import static com.ingot.framework.commons.model.security.UserTypeEnum.ADMIN;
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
 * <p>使用真实事务代理、MyBatis 与 MySQL 验证账号安全边界。</p>
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named="LEDGER_TEST_JDBC_URL", matches=".+/ingot_ledger_test.*")
class AccountFailureIntegrationTest {
    private JdbcTemplate admin, jdbc;
    private IamAccountMapper graceAccounts;
    private String database;
    private IamSecurityMutations mutations;
    private SecurityMutationTransport peer;
    private AccountCredentialRepository accounts;
    @BeforeEach void database() throws Exception {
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
        new ResourceDatabasePopulator(new ClassPathResource("sql/ingot-security-account-adapter/schema.sql"),
                new ClassPathResource("sql/ingot-security-credential-data/schema.sql"),
                new ClassPathResource("sql/ingot-security-credential-data/legacy-expiration.sql")).execute(source);
        jdbc.execute("CREATE TABLE fixture_account(id BIGINT PRIMARY KEY, version BIGINT NOT NULL)");
        jdbc.update("INSERT INTO fixture_account VALUES (1,0)");
        connect(source);
    }

    private void connect(DriverManagerDataSource source) throws Exception {
        jdbc = new JdbcTemplate(source);
        var factory = new MybatisSqlSessionFactoryBean();
        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(IamAccountMapper.class);
        configuration.addMapper(PasswordHistoryMapper.class);
        configuration.addMapper(PasswordExpirationMapper.class);
        factory.setConfiguration(configuration);
        factory.setDataSource(source);
        factory.setMapperLocations(new ClassPathResource("sdk/mapper/AccountLockStateMapper.xml"));
        var session = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        graceAccounts = session.getMapper(IamAccountMapper.class);
        locks = new DefaultLockStatePortAdapter(session.getMapper(AccountLockStateMapper.class));
        history = new PasswordHistoryServiceImpl(session.getMapper(PasswordHistoryMapper.class), encoder);
        expiration = new PasswordExpirationServiceImpl(session.getMapper(PasswordExpirationMapper.class));
        credentials = new DefaultCredentialSecurityService(new DefaultPasswordValidator(loader), history, expiration, loader);
        manager = new DataSourceTransactionManager(source);
        peer = mock(SecurityMutationTransport.class);
        accounts = mock(AccountCredentialRepository.class);
        when(accounts.lockVersion(1L)).thenAnswer(call -> jdbc.queryForObject(
                "SELECT version FROM fixture_account WHERE id=1 FOR UPDATE", Long.class));
        when(accounts.findById(1L)).thenReturn(Optional.of(new AccountCredentialRepository.AccountCredentials(1L,
                "account", "not-a-real-credential", null, null, true, false, null, null, 0L, null, null)));
        mutations = new IamSecurityMutations(jdbc, new DataSourceTransactionManager(source), peer, accounts, new IamMutationStorageGuard(jdbc, LedgerStorageMode.STANDALONE));
        TenantContextHolder.set(2L);
        when(users.findById(1L, ADMIN)).thenReturn(Optional.of(account));
        when(policies.getLockoutPolicy(ADMIN)).thenReturn(new LockoutPolicy(ADMIN, true, 5, 30, 15, 3));
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return null;
        }).when(peer).block(any());
        wire();
    }

    private void wire() {
        var locker = new LockAccountUseCaseService(mutations, users, locks, events, signals, mock(SessionRevocationPort.class));
        worker = new IamAutoLocks(jdbc, mutations, policies, locker);
        var failures = transactional(new AccountFailureService(locks, events, locker, policies, worker));
        login = transactional(new RecordLoginUseCaseService(users, failures, events, credentials));
        confirm = transactional(new ConfirmPasswordUseCaseService(users, failures, encoder));
    }
    @AfterEach void cleanup() { TenantContextHolder.clear(); if (admin != null && database != null) admin.execute("DROP DATABASE " + database); }

    private final UserAccountPort users = mock(UserAccountPort.class);
    private final SecurityEventPort events = mock(SecurityEventPort.class);
    private final AccountLockSignalPort signals = mock(AccountLockSignalPort.class);
    private final AccountLockoutPolicyLoader policies = mock(AccountLockoutPolicyLoader.class);
    private final CredentialPolicyLoader loader = mock(CredentialPolicyLoader.class);
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final UserAccount account = UserAccount.builder().id(1L).userType(ADMIN).username("fixture")
            .version(0L).password(encoder.encode("first")).enabled(true).build();
    private DataSourceTransactionManager manager;
    private LockStatePort locks;
    private PasswordHistoryServiceImpl history;
    private PasswordExpirationServiceImpl expiration;
    private CredentialSecurityService credentials;
    private IamAutoLocks worker;
    private RecordLoginUseCase login;
    private ConfirmPasswordUseCase confirm;

    @SuppressWarnings("unchecked")
    private <T> T transactional(T service) {
        var proxy = new ProxyFactory(service);
        proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        return (T) proxy.getProxy();
    }

    private RecordLoginUseCase.LoginCommand command() {
        return RecordLoginUseCase.LoginCommand.builder().userId(1L).userType(ADMIN).username("fixture").tenantId(2L).build();
    }

    private void wrongPassword() {
        assertThrows(ConfirmPasswordFailedException.class, () -> confirm.confirm(ConfirmPasswordUseCase.ConfirmPasswordCommand
                .builder().userId(1L).userType(ADMIN).password("incorrect").build()));
    }

    private int count() {
        return locks.findByUser(1L, ADMIN).map(LockState::getFailedLoginCount).orElse(0);
    }

    @Test void rejectedConfirmationKeepsFailure() {
        wrongPassword();
        assertEquals(1, count());
    }

    @Test void thresholdCommitsExactlyOneLock() {
        for (int i = 0; i < 4; i++) login.recordFailure(command());
        assertEquals(4, count());
        login.recordFailure(command());
        login.recordFailure(command());
        assertEquals(5, count());
        assertTrue(locks.findByUser(1L, ADMIN).orElseThrow().isLocked());
        verify(peer).block(any());
        verify(signals).writeLocked(any());
    }

    @Test void registrationStoresUsableHistory() {
        when(loader.loadPolicies()).thenReturn(List.of(new PasswordHistoryPolicy(encoder)));
        when(users.save(any())).thenAnswer(invocation -> {
            UserAccount user = invocation.getArgument(0);
            user.setId(1L);
            return user;
        });
        RegisterUserUseCase register = transactional(new RegisterUserUseCaseService(users, locks, events, credentials,
                mock(InitialPasswordService.class), encoder));
        var created = register.register(RegisterUserUseCase.RegisterUserCommand.builder()
                .username("fixture").userType(ADMIN).password("first").build());
        assertTrue(history.isPasswordUsed(1L, "first", 5));
        assertEquals(created.getPassword(), history.getRecentHistory(1L, 5).getFirst().getPasswordHash());
    }

    @Test void neverExpiresClearsBothDates() {
        expiration.initExpiration(1L, 30, 3, 7);
        expiration.updateLastChanged(1L, 0, 3, 7);
        assertNull(expiration.getByUserId(1L).getExpiresAt());
        assertNull(expiration.getByUserId(1L).getNextWarningAt());
        expiration.initExpiration(2L, 0, 3, 7);
    }

    @Test void shortenedPolicyConsumesGraceEvenWhenStoredDateIsFuture() {
        expiration.initExpiration(1L, 90, 3, 7);
        jdbc.update("UPDATE fw_security_password_expiration SET last_changed_at=UTC_TIMESTAMP()-INTERVAL 35 DAY");
        var policy = new PasswordExpirationPolicy();
        policy.setMaxDays(30);
        when(loader.loadPolicies()).thenReturn(List.of(policy));
        assertEquals(2, credentials.consumeGraceLoginOnSuccess(1L));
    }

    @Test void unavailableCredentialFactsBlockLogin() {
        var service = mock(CredentialSecurityService.class);
        when(service.validate(any())).thenThrow(new DataAccessResourceFailureException("fixture"));
        var support = new AuthContextSupport(service, locks, policies, mock(InitialPasswordService.class), users);
        var result = new UserDetailsResponse();
        result.setEnabled(true);
        assertThrows(DataAccessResourceFailureException.class, () -> support.fill(result, 1L, ADMIN));
        assertEquals(0, count());
    }
    @Test void realStepUpGuardKeepsBusinessErrorAndCount() {
        var guard = new SensitiveConfirmationGuard(confirm);
        var actor = new ActiveIdentity(new AuthorizationContext(AuthorizationDomain.PLATFORM, null, "1", "1001"),
                "0", "0", null);
        var denial = assertThrows(BizException.class, () -> guard.require(actor,
                new SensitiveConfirmation(SensitiveConfirmationKind.LOGIN_PASSWORD, "incorrect")));
        assertEquals(IamReasonCode.STEP_UP_FAILED.getCode(), denial.getCode());
        assertEquals(1, count());
    }

    @Test void phoneFailureResolvesExistingAccountButUnknownLoginIsIgnored() {
        var api = new InnerLoginRecordAPI(login, users);
        var dto = new com.ingot.cloud.iam.api.model.dto.auth.LoginRecordDTO();
        dto.setUsername("unknown");
        api.record(dto);
        assertEquals(0, count());
        dto.setUsername("fixture-phone");
        when(users.findByPhone("fixture-phone", ADMIN)).thenReturn(Optional.of(account));
        api.record(dto);
        assertEquals(1, count());
    }

    @Test void pendingSuccessHttpCallbackIsUnavailableWithoutClearingCount() throws Exception {
        doThrow(new DataAccessResourceFailureException("offline")).when(peer).block(any());
        var http = MockMvcBuilders.standaloneSetup(new InnerLoginRecordAPI(login, users))
                .setControllerAdvice(new SecurityMutationExceptionAdvice()).build();
        for (int i = 0; i < 5; i++) {
            http.perform(post("/inner/user/login/record").contentType("application/json")
                    .content("""
                        {"success":false,"userId":1,"tenantId":2}
                        """)).andExpect(status().isOk());
        }
        http.perform(post("/inner/user/login/record").contentType("application/json")
                .content("""
                    {"success":true,"userId":1,"tenantId":2}
                    """)).andExpect(status().isServiceUnavailable());
        assertNotNull(pending());
        assertEquals(5, count());
        verifyNoInteractions(signals);
    }

    @Test void missingAuthorityOrNoOpCannotPassIamReadiness() {
        var readiness = new IamSecurityMutationConfiguration();
        var initial = mock(InitialPasswordService.class);
        var writes = mock(UserCredentialPort.class);
        readiness.durableAccountMutationRequired(mutations, worker, locks, users, writes, history, expiration, initial)
                .afterSingletonsInstantiated();
        var noHistory = new com.ingot.framework.security.credential.service.impl.NoOpPasswordHistoryService();
        assertThrows(IllegalStateException.class, () -> readiness.durableAccountMutationRequired(
                mutations, worker, locks, users, writes, noHistory, expiration, initial).afterSingletonsInstantiated());
    }

    private void fail(int attempts) {
        for (int i = 0; i < attempts; i++) login.recordFailure(command());
    }

    private String pending() {
        return locks.findByUser(1L, ADMIN).orElseThrow().getPendingAutoLockId();
    }

    private void due() {
        jdbc.update("UPDATE iam_security_mutation SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE status='PREPARED'");
    }

    private void assertSingleLock() {
        assertNull(pending());
        assertEquals(5, count());
        assertTrue(locks.findByUser(1L, ADMIN).orElseThrow().isLocked());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM iam_security_mutation WHERE status='COMMITTED'", Integer.class));
        verify(signals).writeLocked(any());
        verify(events).publishEvent(argThat(event -> event.getEventType()
                == com.ingot.cloud.security.api.model.enums.SecurityEventType.ACCOUNT_LOCKED
                && Long.valueOf(2L).equals(event.getTenantId())));
    }

    @Test void expiredWindowResetsThenSharedStepUpThresholdCommits() {
        fail(4);
        jdbc.update("UPDATE fw_security_account_lock_state SET last_failed_at=UTC_TIMESTAMP()-INTERVAL 15 MINUTE");
        wrongPassword();
        assertEquals(1, count());
        login.recordSuccess(command());
        assertEquals(0, count());
        fail(4);
        wrongPassword();
        assertSingleLock();
    }

    @Test void concurrentRequestsCrossThresholdOnce() throws Exception {
        try (var pool = Executors.newFixedThreadPool(8)) {
            var tasks = new ArrayList<Future<?>>();
            for (int i = 0; i < 12; i++) tasks.add(pool.submit(() -> login.recordFailure(command())));
            for (var task : tasks) task.get(15, TimeUnit.SECONDS);
        }
        assertSingleLock();
        verify(peer).block(any());
    }

    @Test void failedIntentInsertRollsBackCountWithIt() {
        fail(4);
        jdbc.execute("CREATE TRIGGER reject_intent BEFORE INSERT ON iam_security_mutation FOR EACH ROW "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='injected failure'");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> login.recordFailure(command()));
        assertEquals(4, count());
        assertNull(pending());
        verifyNoInteractions(peer, signals);
    }

    @Test void lostReplyIsRetriedWithSameIdAndTenantAfterRestart() {
        doThrow(new DataAccessResourceFailureException("reply lost")).doNothing().when(peer).block(any());
        TenantContextHolder.set(71L);
        fail(5);
        String original = pending();
        assertNotNull(original);
        assertFalse(locks.findByUser(1L, ADMIN).orElseThrow().isLocked());
        assertThrows(DataAccessResourceFailureException.class, () -> login.recordSuccess(command()));
        assertThrows(DataAccessResourceFailureException.class, () -> confirm.confirm(
                ConfirmPasswordUseCase.ConfirmPasswordCommand.builder().userId(1L).userType(ADMIN).password("first").build()));
        assertThrows(DataAccessResourceFailureException.class, () -> mutations.execute(1L, ADMIN,
                SecurityMutationType.UNLOCK, () -> null));
        fail(2);
        assertEquals(5, count());
        verifyNoInteractions(signals);
        mutations = new IamSecurityMutations(jdbc, manager, peer, accounts,
                new IamMutationStorageGuard(jdbc, LedgerStorageMode.STANDALONE));
        wire();
        when(policies.getLockoutPolicy(ADMIN)).thenReturn(new LockoutPolicy(ADMIN, true, 20, 0, 15, 3));
        due();
        worker.reconcile();
        worker.reconcile();
        assertSingleLock();
        assertTrue(locks.findByUser(1L, ADMIN).orElseThrow().isPermanentLock());
        assertEquals(71L, TenantContextHolder.get());
        verify(peer, times(2)).block(argThat(request -> original.equals(request.id()) && request.tenantId() == 2L));
    }

    @Test void expiredWorkerCannotCommitAfterReplacementEvenWhenItsRpcReturnsLate() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).doNothing().when(peer).block(any());
        fail(4);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var old = pool.submit(() -> login.recordFailure(command()));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                String original = pending();
                assertNotNull(original);
                jdbc.update("UPDATE fixture_account SET version=1");
                jdbc.update("UPDATE iam_security_mutation SET deadline=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND");
                due();
                worker.reconcile();
                assertEquals("ROLLED_BACK", jdbc.queryForObject("SELECT status FROM iam_security_mutation WHERE id=?",
                        String.class, original));
                assertEquals(1, jdbc.queryForObject("SELECT expected_version FROM iam_security_mutation "
                        + "WHERE status='COMMITTED' AND tenant_id=2", Integer.class));
            } finally {
                release.countDown();
            }
            old.get(10, TimeUnit.SECONDS);
        }
        assertSingleLock();
    }

    @Test void crashAfterBlockBeforeCommitKeepsIntentWithoutSignal() {
        doThrow(new AssertionError("simulated worker termination")).doNothing()
                .when(users).updateLockStatus(1L, ADMIN, true);
        assertThrows(AssertionError.class, () -> fail(5));
        assertNotNull(pending());
        verifyNoInteractions(signals);
        assertEquals("PREPARED", jdbc.queryForObject("SELECT status FROM iam_security_mutation", String.class));
        due();
        worker.reconcile();
        assertSingleLock();
    }

    @Test void disabledPolicyPausesPendingWithoutResettingItsCount() {
        doThrow(new DataAccessResourceFailureException("reply lost")).doNothing().when(peer).block(any());
        fail(5);
        String id = pending();
        when(policies.getLockoutPolicy(ADMIN)).thenReturn(new LockoutPolicy(ADMIN, false, 5, 30, 15, 3));
        due();
        worker.reconcile();
        assertEquals(id, pending());
        verifyNoInteractions(signals);
        when(policies.getLockoutPolicy(ADMIN)).thenReturn(new LockoutPolicy(ADMIN, true, 5, 30, 15, 3));
        due();
        worker.reconcile();
        assertSingleLock();
    }

    @Test void memberCountsAndLocksLocallyWithoutMutation() {
        var type = UserTypeEnum.APP;
        when(policies.getLockoutPolicy(type)).thenReturn(new LockoutPolicy(type, true, 2, 30, 15, 1));
        var local = new com.ingot.framework.security.account.domain.support.LocalAccountMutationPort(manager);
        var locker = new LockAccountUseCaseService(local, users, locks, events, signals, mock(SessionRevocationPort.class));
        var boundary = new com.ingot.framework.security.account.domain.config.AccountDomainAutoConfiguration()
                .localFailureTransactions(manager);
        var failures = new AccountFailureService(locks, events, locker, policies, boundary);
        for (int i = 0; i < 3; i++) failures.record(AccountSecurityEvent.loginFailure(1L, type, null, null, null));
        var state = locks.findByUser(1L, type).orElseThrow();
        assertTrue(state.isLocked());
        assertEquals(2, state.getFailedLoginCount());
        assertNull(state.getPendingAutoLockId());
        verifyNoInteractions(peer);
        verify(signals).writeLocked(any());
    }
    private PasswordHistoryPolicy historyPolicy(int size) {
        var policy = new PasswordHistoryPolicy(encoder);
        policy.setCheckCount(size);
        return policy;
    }

    private CredentialValidateRequest candidate(String raw) {
        return CredentialValidateRequest.builder().userId(1L).userType(ADMIN)
                .scene(CredentialScene.CHANGE_PASSWORD).password(raw).build();
    }

    @Test void effectiveHistorySizeAndVersionOrderSurviveSlotReuseAndPolicyChanges() {
        var values = new ArrayList<String>();
        for (int i = 0; i < 9; i++) {
            String encoded = encoder.encode("candidate-" + i);
            history.saveEncodedHistory(1L, encoded, null, 7);
            values.addFirst(encoded);
        }
        jdbc.update("UPDATE fw_security_password_history SET created_at=UTC_TIMESTAMP()");
        assertEquals(values.subList(0, 7), history.getRecentHistory(1L, 10).stream()
                .map(item -> item.getPasswordHash()).toList());
        when(loader.loadPolicies()).thenReturn(List.of(historyPolicy(7)));
        assertThrows(BizException.class, () -> credentials.preparePassword(candidate("candidate-2"), values.getFirst()));
        when(loader.loadPolicies()).thenReturn(List.of(historyPolicy(2)));
        var plan = credentials.preparePassword(candidate("candidate-2"), values.getFirst());
        when(loader.loadPolicies()).thenReturn(List.of(historyPolicy(8)));
        plan.persist(1L, encoder.encode("candidate-2"), false);
        var rows = history.getRecentHistory(1L, 10);
        assertEquals(2, rows.size());
        assertEquals(10L, rows.getFirst().getVersion());
        assertEquals(values.getFirst(), rows.getLast().getPasswordHash());
        assertTrue(history.isPasswordUsed(1L, "candidate-2", 2));
        assertFalse(history.isPasswordUsed(1L, "candidate-7", 2));
        verify(loader, times(2)).loadPolicies();
    }

    @Test void disabledPoliciesDoNotAccessTablesOrBackfillLostHistory() {
        jdbc.execute("RENAME TABLE fw_security_password_history TO hidden_history, "
                + "fw_security_password_expiration TO hidden_expiration");
        when(loader.loadPolicies()).thenReturn(List.of());
        var plan = credentials.preparePassword(candidate("second"), account.getPassword());
        var encoded = encoder.encode("second");
        plan.persist(1L, encoded, true);
        assertTrue(credentials.validate(CredentialValidateRequest.builder().userId(1L)
                .scene(CredentialScene.LOGIN).userType(ADMIN).build()).isPassed());
        assertEquals(-1, credentials.consumeGraceLoginOnSuccess(1L));
        jdbc.execute("RENAME TABLE hidden_history TO fw_security_password_history, "
                + "hidden_expiration TO fw_security_password_expiration");
        when(loader.loadPolicies()).thenReturn(List.of(historyPolicy(0)));
        assertThrows(IllegalStateException.class, () -> credentials.preparePassword(candidate("third"), encoded));
        when(loader.loadPolicies()).thenReturn(List.of(historyPolicy(5)));
        credentials.preparePassword(candidate("third"), encoded).persist(1L, encoder.encode("third"), false);
        assertEquals(2, history.getRecentHistory(1L, 5).size());
        assertTrue(history.isPasswordUsed(1L, "second", 5));
        assertFalse(history.isPasswordUsed(1L, "first", 5));
    }

    private ChangePasswordUseCase changeService() {
        var writes = mock(UserCredentialPort.class);
        jdbc.execute("ALTER TABLE fixture_account ADD encoded VARCHAR(200), ADD must_change BOOLEAN DEFAULT 0");
        jdbc.update("UPDATE fixture_account SET encoded=?", account.getPassword());
        when(users.findById(1L, ADMIN)).thenAnswer(call -> Optional.of(jdbc.queryForObject(
                "SELECT * FROM fixture_account WHERE id=1", (rs, i) -> UserAccount.builder().id(1L).userType(ADMIN)
                        .username("fixture").password(rs.getString("encoded")).version(rs.getLong("version"))
                        .mustChangePwd(rs.getBoolean("must_change")).build())));
        when(accounts.findById(1L)).thenAnswer(call -> Optional.of(new AccountCredentialRepository.AccountCredentials(
                1L, "fixture", null, null, null, true, false, null, null,
                jdbc.queryForObject("SELECT version FROM fixture_account", Long.class), null, null)));
        when(writes.updatePassword(eq(1L), eq(ADMIN), anyString(), any(), anyLong(), anyBoolean()))
                .thenAnswer(call -> jdbc.update("UPDATE fixture_account SET encoded=?,must_change=?,version=version+1 "
                                + "WHERE id=1 AND version=?", (String) call.getArgument(2), (Boolean) call.getArgument(5),
                        (Long) call.getArgument(4)) == 1);
        return new ChangePasswordUseCaseService(mutations, users, writes, events, mock(SessionRevocationPort.class),
                credentials, encoder);
    }

    private ChangePasswordUseCase.ResetPasswordCommand reset(String password) {
        return ChangePasswordUseCase.ResetPasswordCommand.builder().userId(1L).userType(ADMIN).newPassword(password).build();
    }

    @Test void resetFirstChangeAndSelfChangeCarryCurrentHashAndRejectReusedPasswords() {
        var service = changeService();
        when(loader.loadPolicies()).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return List.of(historyPolicy(4), new PasswordExpirationPolicy());
        });
        // 模拟旧注册流程的二次编码行，不对存量哈希反算或重新编码。
        history.saveHistory(1L, account.getPassword(), 4);
        assertThrows(BizException.class, () -> service.resetPassword(reset("first")));
        service.resetPassword(reset("temporary"));
        assertTrue(history.isPasswordUsed(1L, "first", 4));
        assertTrue(expiration.getByUserId(1L).getForceChange());
        assertEquals(users.findById(1L, ADMIN).orElseThrow().getPassword(),
                history.getRecentHistory(1L, 4).getFirst().getPasswordHash());
        service.forceChangePassword(ChangePasswordUseCase.ForceChangePasswordCommand.builder()
                .userId(1L).userType(ADMIN).newPassword("third").build());
        assertFalse(expiration.getByUserId(1L).getForceChange());
        service.changePassword(ChangePasswordUseCase.ChangePasswordCommand.builder().userId(1L).userType(ADMIN)
                .oldPassword("third").newPassword("fourth").confirmPassword("fourth").build());
        for (var old : List.of("first", "temporary", "third", "fourth")) {
            assertTrue(history.isPasswordUsed(1L, old, 4));
            assertThrows(BizException.class, () -> service.resetPassword(reset(old)));
        }
        verify(peer, times(3)).block(any());
    }

    @Test void versionConflictAndLateWriteFailureCannotAdvanceHistoryOrCredentials() {
        var service = changeService();
        when(loader.loadPolicies()).thenReturn(List.of(historyPolicy(2)));
        var action = service.prepareResetPassword(reset("new"));
        jdbc.update("UPDATE fixture_account SET version=1");
        assertThrows(RuntimeException.class, action::run);
        assertTrue(history.getRecentHistory(1L, 5).isEmpty());
        doThrow(new IllegalStateException("injected rollback")).when(events).publishEvent(any());
        assertThrows(IllegalStateException.class, () -> service.resetPassword(reset("new")));
        assertTrue(history.getRecentHistory(1L, 5).isEmpty());
        assertEquals(account.getPassword(), users.findById(1L, ADMIN).orElseThrow().getPassword());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM iam_security_mutation WHERE status='ROLLED_BACK'", Integer.class));
    }

    @Test void loginAndDebitUseAccountTimeIncludingEqualityAndNeverGoNegative() throws Exception {
        var policy = new PasswordExpirationPolicy();
        policy.setMaxDays(10);
        var now = LocalDateTime.now(ZoneOffset.UTC);
        var cutoff = now.minusDays(10);
        assertFalse(policy.expiredAt(cutoff, now.minusNanos(1)));
        assertTrue(policy.expiredAt(cutoff, now));
        when(loader.loadPolicies()).thenReturn(List.of(policy));
        expiration.initExpiration(1L, 90, 3, 7);
        assertEquals(-1, credentials.consumeGraceLoginOnSuccess(1L, now));
        var request = CredentialValidateRequest.builder().userId(1L).userType(ADMIN).passwordChangedAt(cutoff)
                .manualProcessError(true).scene(CredentialScene.LOGIN).build();
        assertTrue(credentials.validate(request).hasWarnings());
        try (var pool = Executors.newFixedThreadPool(6)) {
            var tasks = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 6; i++) tasks.add(pool.submit(() -> credentials.consumeGraceLoginOnSuccess(1L, cutoff)));
            for (var task : tasks) assertTrue(task.get(5, TimeUnit.SECONDS) >= 0);
        }
        assertEquals(0, expiration.getByUserId(1L).getGraceLoginRemaining());
        assertFalse(credentials.validate(request).isPassed());
        policy.setMaxDays(90);
        assertTrue(credentials.validate(request).isPassed());
        assertEquals(-1, credentials.consumeGraceLoginOnSuccess(1L, cutoff));
    }

    /** 子进程只连接父用例建好的随机库。阻断回执使用独立连接，故意停在事务两侧。 */
    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[0].matches("ingot_mutation_it_[0-9a-f]{32}")) throw new IllegalArgumentException();
        var fixture = new AccountFailureIntegrationTest();
        String url = System.getenv("LEDGER_TEST_JDBC_URL").replace("/ingot_ledger_test", "/" + args[0]);
        var source = new DriverManagerDataSource(url, "root", System.getenv("LEDGER_TEST_JDBC_PASSWORD"));
        fixture.connect(source);
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            if ("before".equals(args[1])) {
                System.out.println("READY_TO_STOP");
                Thread.sleep(60000);
            }
            SecurityMutationRequest request = call.getArgument(0);
            fixture.jdbc.update("INSERT INTO fixture_block VALUES(?)", request.id());
            return null;
        }).when(fixture.peer).block(any());
        doAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            System.out.println("READY_TO_STOP");
            Thread.sleep(60000);
            return null;
        }).when(fixture.users).updateLockStatus(1L, ADMIN, true);
        fixture.fail(5);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"before", "after"})
    void terminatedJvmResumesPendingLockWithoutReplayingFailure(String point) throws Exception {
        jdbc.execute("CREATE TABLE fixture_block(id VARCHAR(64) PRIMARY KEY)");
        String classpath = System.getProperty("java.class.path");
        if (getClass().getClassLoader() instanceof java.net.URLClassLoader loader) {
            var entries = new ArrayList<String>();
            for (var url : loader.getURLs()) entries.add(Path.of(url.toURI()).toString());
            classpath = String.join(java.io.File.pathSeparator, entries);
        }
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, getClass().getName(), database, point).redirectErrorStream(true).start();
        try {
            var ready = CompletableFuture.supplyAsync(() -> process.inputReader().lines()
                    .anyMatch(line -> "READY_TO_STOP".equals(line)));
            assertTrue(ready.get(30, TimeUnit.SECONDS));
            assertNotNull(pending());
            assertEquals("before".equals(point) ? 0 : 1,
                    jdbc.queryForObject("SELECT COUNT(*) FROM fixture_block", Integer.class));
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
        doAnswer(call -> {
            SecurityMutationRequest request = call.getArgument(0);
            jdbc.update("INSERT INTO fixture_block VALUES(?) ON DUPLICATE KEY UPDATE id=id", request.id());
            return null;
        }).when(peer).block(any());
        due();
        worker.reconcile();
        assertSingleLock();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM fixture_block", Integer.class));
    }

    private static final Instant CHANGED = Instant.parse("2020-01-02T03:04:05.123456Z");
    private PasswordGraceRepository grace(String mode, PasswordWindow policy) {
        jdbc.execute("""
                CREATE TABLE iam_account(id BIGINT PRIMARY KEY, enabled BOOLEAN DEFAULT TRUE, deleted_at DATETIME(6),
                 must_change_password BOOLEAN DEFAULT FALSE, password_changed_at DATETIME(6), password_grace_state JSON,
                 version BIGINT DEFAULT 1, last_login_at DATETIME(6))
                """);
        jdbc.update("INSERT INTO iam_account(id,password_changed_at) VALUES(1,'2020-01-02 03:04:05.123456')");
        when(loader.passwordWindow()).thenReturn(policy);
        return new PasswordGraceRepository(graceAccounts, loader, manager, mode);
    }

    private CredentialGrace.Request reserveRequest(String id, PasswordWindow policy) {
        return CredentialGrace.Request.create(CredentialGrace.hash(id), 1, CHANGED.toString(), 2, policy.version(),
                Instant.now().plusSeconds(15));
    }

    @Test void accountLockMakesLastSlotExclusiveAndResetInvalidatesOnlyOlderCycle() throws Exception {
        var policy = new PasswordWindow(72, 30, 7, 1);
        var store = grace("TARGET", policy);
        jdbc.execute("DROP TABLE fw_security_password_expiration");
        var a = reserveRequest("a", policy);
        var b = reserveRequest("b", policy);
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> { start.await(); return store.reserve(a); });
            var second = workers.submit(() -> { start.await(); return store.reserve(b); });
            start.countDown();
            var one = first.get(); var two = second.get();
            assertEquals(java.util.Set.of("RESERVED", "DENIED"), java.util.Set.of(one.status(), two.status()));
            var winning = one.status().equals("RESERVED") ? a : b;
            assertEquals("RESERVED", store.reserve(winning).status());
            assertEquals(0, store.remaining(1, CHANGED, 1));
            assertEquals("DENIED", store.resolve(new CredentialGrace.Resolution(winning, "ABORTED")).status());
            var outcome = new CredentialGrace.Resolution(winning, "ACTIVATED");
            assertEquals("USED", store.resolve(outcome).status());
            assertEquals("USED", store.resolve(outcome).status());
            assertFalse(jdbc.queryForObject("SELECT password_grace_state FROM iam_account", String.class).contains("operation"));
            jdbc.update("UPDATE iam_account SET version=version+1, last_login_at=UTC_TIMESTAMP(6)");
            assertEquals(2, store.remaining(1, CHANGED, 3));
            when(loader.passwordWindow()).thenReturn(new PasswordWindow(72, 0, 7, 1));
            assertEquals("DENIED", store.reserve(winning).status());
            when(loader.passwordWindow()).thenReturn(policy);
            assertEquals(0, store.remaining(1, CHANGED, 1));
            jdbc.update("UPDATE iam_account SET password_changed_at=UTC_TIMESTAMP(6),password_grace_state=NULL");
            assertEquals("SUPERSEDED", store.resolve(outcome).status());
            assertEquals("DENIED", store.reserve(winning).status());
        }
    }

    @Test void legacyMirrorReservesBeforeUseAndOnlySignedAbortCanReleaseAfterDeadline() {
        var policy = new PasswordWindow(72, 30, 7, 3);
        var store = grace("MIRROR", policy);
        store.mirrorPassword(1,30,7,3);
        var first = reserveRequest("login", policy);
        assertEquals("RESERVED", store.reserve(first).status());
        assertEquals(2, expiration.getByUserId(1L).getGraceLoginRemaining());
        var old = CredentialGrace.Request.create(CredentialGrace.hash("late"),1, CHANGED.toString(), 2, policy.version(),
                Instant.now().minusSeconds(600));
        jdbc.update("""
                UPDATE iam_account SET password_grace_state=JSON_ARRAY_APPEND(password_grace_state, '$.uses',
                 JSON_OBJECT('digest',?,'operation',?,'deadline',?,'state','RESERVED'))
                """, old.digest(), old.operation(), old.deadline());
        assertEquals(1, store.remaining(1, CHANGED, 3));
        assertEquals("DENIED", store.reserve(old).status());
        var abort = new CredentialGrace.Resolution(old, "ABORTED");
        assertEquals("RELEASED", store.resolve(abort).status());
        assertEquals("RELEASED", store.resolve(abort).status());
        assertEquals("DENIED", store.reserve(old).status());
        assertEquals(2, store.remaining(1, CHANGED, 3));
        assertEquals(2, expiration.getByUserId(1L).getGraceLoginRemaining());
        jdbc.update("UPDATE iam_account SET password_grace_state=JSON_SET(password_grace_state,'$.v',2)");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> store.remaining(1, CHANGED, 3));
    }

    @Test void targetLoginReadsOnlyAccountAndDisabledPolicyNeverQueriesGraceOrLegacy() {
        var policy = new PasswordWindow(72, 90, 7, 3);
        var store = grace("TARGET", policy);
        ((DefaultCredentialSecurityService) credentials).setAccountState(store);
        jdbc.execute("DROP TABLE fw_security_password_expiration");
        var support = new com.ingot.framework.security.account.web.support.AuthContextSupport(
                credentials, locks, policies, mock(InitialPasswordService.class), users);
        support.setAccountState(store);
        account.setPasswordChangedAt(java.time.LocalDateTime.ofInstant(CHANGED, java.time.ZoneOffset.UTC));
        when(users.findById(1L, ADMIN)).thenReturn(java.util.Optional.of(account));
        var result = new com.ingot.framework.commons.model.security.UserDetailsResponse();
        result.setEnabled(true);
        support.fill(result, 1L, ADMIN);
        assertTrue(result.getMeta().get(CredentialGrace.META).toString().startsWith("reserve|"));
        jdbc.execute("DROP TABLE iam_account");
        when(loader.passwordWindow()).thenReturn(new PasswordWindow(72, 0, 7, 3));
        support.fill(result, 1L, ADMIN);
        assertTrue(result.getMeta().get(CredentialGrace.META).toString().startsWith("current|"));
        assertEquals(-1, credentials.prepareGraceLogin().consume(1L, () -> org.junit.jupiter.api.Assertions.fail("unexpected read")));
        account.setMustChangePwd(true);
        support.fill(result, 1L, ADMIN);
        assertFalse(result.getCredentialsNonExpired());
    }

    @Test void shadowWritesBothModelsAndTargetDoesNotAsynchronouslyConsumeAgain() {
        var policy = new PasswordWindow(72,30,7,3);
        var shadow = grace("SHADOW", policy);
        shadow.mirrorPassword(1,30,7,3);
        assertEquals("DENIED", shadow.reserve(reserveRequest("shadow", policy)).status());
        assertEquals(2, shadow.consumeLegacy(1, CHANGED, 3));
        assertEquals(2, shadow.remaining(1, CHANGED, 3));
        assertEquals(2, expiration.getByUserId(1L).getGraceLoginRemaining());
        var target = new PasswordGraceRepository(graceAccounts, loader, manager, "TARGET");
        assertEquals(-1, target.consumeLegacy(1, CHANGED, 3));
        assertEquals(2, target.remaining(1, CHANGED, 3));
        var blocked = reserveRequest("blocked", policy);
        jdbc.update("INSERT INTO fw_security_account_lock_state(user_id,user_type,locked) VALUES (1,'0',1) ON DUPLICATE KEY UPDATE locked=1");
        assertEquals("DENIED", target.reserve(blocked).status());
        jdbc.update("UPDATE fw_security_account_lock_state SET locked=0");
        when(loader.passwordWindow()).thenReturn(new PasswordWindow(72,90,7,1));
        assertEquals("DENIED", target.reserve(blocked).status());
        assertEquals(2, target.remaining(1,CHANGED,3));
    }

    @Test void signedAuthCallsRoundTripThroughIamMvcAndRejectReplayedPaths() throws Exception {
        var policy = new PasswordWindow(72, 30, 7, 1);
        var store = grace("TARGET", policy);
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var props = new SecurityMutationPeerProperties();
        props.setBaseUrl(java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
        String secret = java.util.Base64.getEncoder().encodeToString(new byte[32]);
        props.setClientId("auth-mutation");
        props.setClientSecret(secret);
        props.setCallers(java.util.Map.of("auth-mutation", secret));
        var transport = new SecurityMutationTransport(props);
        var mvc = MockMvcBuilders.standaloneSetup(new InnerCredentialGraceAPI(transport, store)).build();
        server.createContext("/", exchange -> {
            try {
                var postRequest = post(exchange.getRequestURI()).contentType("application/json")
                        .content(exchange.getRequestBody().readAllBytes());
                for (String header : java.util.List.of(SessionAuthorityConstants.KEY_ID_HEADER,
                        SessionAuthorityConstants.SIGNED_AT_HEADER, SessionAuthorityConstants.SIGNATURE_HEADER)) {
                    postRequest.header(header, exchange.getRequestHeaders().getFirst(header));
                }
                var response = mvc.perform(postRequest).andReturn().getResponse();
                byte[] bytes = response.getContentAsByteArray();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(response.getStatus(), bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (Exception failure) {
                exchange.sendResponseHeaders(500, -1);
            } finally { exchange.close(); }
        });
        server.start();
        try {
            var request = reserveRequest("signed", policy);
            assertEquals("RESERVED", transport.reserve(request).status());
            assertEquals("USED", transport.resolve(new CredentialGrace.Resolution(request, "ACTIVATED")).status());
            var wrong = new MockHttpServletRequest("POST", SecurityMutationTransport.RESOLVE_PATH);
            String time = Instant.now().toString();
            wrong.addHeader(SessionAuthorityConstants.KEY_ID_HEADER, "auth-mutation");
            wrong.addHeader(SessionAuthorityConstants.SIGNED_AT_HEADER, time);
            wrong.addHeader(SessionAuthorityConstants.SIGNATURE_HEADER,
                    com.ingot.framework.commons.utils.SessionAuthoritySignature.sign(secret, "auth-mutation", time, "POST",
                            SecurityMutationTransport.RESERVE_PATH, request));
            assertThrows(org.springframework.security.access.AccessDeniedException.class,
                    () -> transport.verifyGrace(wrong, new CredentialGrace.Resolution(request, "ABORTED")));
            wrong.setRequestURI(SecurityMutationTransport.RESERVE_PATH);
            assertThrows(org.springframework.security.access.AccessDeniedException.class,
                    () -> transport.verifyGrace(wrong, reserveRequest("different", policy)));
            jdbc.execute("DROP TABLE iam_account");
            assertThrows(org.springframework.dao.DataAccessResourceFailureException.class, () -> transport.reserve(request));
        } finally { server.stop(0); }
    }

    @Test void actualPasswordWriteClearsOnlyTheMatchingCycleAndRollsBackAtomically() {
        var policy = new PasswordWindow(72, 30, 7, 1);
        var store = grace("TARGET", policy);
        jdbc.execute("ALTER TABLE iam_account ADD password_hash VARCHAR(300), ADD updated_at DATETIME(6)");
        var writes = new com.ingot.cloud.iam.infrastructure.persistence.AccountWriteRepository(null, graceAccounts, null);
        assertEquals("RESERVED", store.reserve(reserveRequest("reset", policy)).status());
        var now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        assertEquals(0, writes.updatePassword(1,"fixture",now,0L,true));
        new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(status -> {
            assertEquals(1, writes.updatePassword(1,"fixture",now,1L,true));
            assertEquals(1, store.remaining(1,now.toInstant(java.time.ZoneOffset.UTC),1));
            status.setRollbackOnly();
        });
        assertEquals(0, store.remaining(1,CHANGED,1));
        assertEquals(1, writes.updatePassword(1,"fixture",now,1L,true));
        assertEquals(1, store.remaining(1,now.toInstant(java.time.ZoneOffset.UTC),1));
        assertTrue(jdbc.queryForObject("SELECT must_change_password FROM iam_account", Boolean.class));
    }

    @Test void iamSoftDeleteRetainsSecurityFactsWithoutLegacyTable() {
        assertTrue(new IamUserAccountPortAdapter(null, null, null).retainSecurityOnDelete());
        when(users.retainSecurityOnDelete()).thenReturn(true);
        when(users.findById(1L, ADMIN)).thenReturn(java.util.Optional.of(account));
        jdbc.execute("DROP TABLE fw_security_password_expiration");
        var recording = mock(SecurityEventPort.class);
        var locking = mock(LockStatePort.class);
        var hashes = mock(PasswordHistoryService.class);
        var service = new DeleteAccountUseCaseService(users, locking, recording, hashes, expiration);
        service.deleteAccount(DeleteAccountUseCase.DeleteAccountCommand.builder().userId(1L).userType(ADMIN).build());
        verify(users).delete(1L, ADMIN);
        verifyNoInteractions(hashes, locking);
        verify(recording).publishEvent(any());
    }
}
