package com.ingot.cloud.auth.ledger;

import java.util.stream.Stream;
import com.ingot.cloud.auth.config.SecurityLedgerConfiguration;
import com.ingot.framework.commons.model.security.LedgerStorageMode;
import com.ingot.framework.security.oauth2.server.authorization.SecurityLedgerStorageProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

/**
 * <p>验证实际Auth装配方法在全profile传递显式模式，普通部署从不隐式初始化账本。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerStorageWiringTest {
    @Test
    void rejectsRetiredProjectionAndPasswordOptionsAtBindingOrAssembly() {
        String key = LedgerProperties.PREFIX + ".projection-writes-enabled";
        var environment = new MockEnvironment().withProperty(key, "false");
        assertTrue(Binder.get(environment).bind(LedgerProperties.PREFIX, LedgerProperties.class).isBound());
        environment.setProperty(key, "true");
        assertThrows(BindException.class, () -> Binder.get(environment).bind(LedgerProperties.PREFIX, LedgerProperties.class));
        var config = new SecurityLedgerConfiguration();
        var store = mock(JdbcSecurityLedger.class);
        assertNotNull(config.ledgerCredentialAdmission(store, "TARGET"));
        for (var mode : java.util.List.of("SHADOW", "MIRROR"))
            assertThrows(IllegalArgumentException.class, () -> config.ledgerCredentialAdmission(store, mode));
    }

    @Test
    void compactWritesRequireAnErasureWorkerAndExplicitRegisteredApps() {
        var config = new SecurityLedgerConfiguration();
        var properties = new LedgerProperties();
        properties.setApps(java.util.Map.of("tenant-admin", new LedgerBffSettings.App("client",
                com.ingot.framework.commons.model.iam.AuthorizationDomain.TENANT)));
        assertFalse(properties.isRecoveryErasureEnabled());
        assertTrue(config.ledgerBffSettings(properties).compactApps().isEmpty());
        properties.setCompactBffApps(java.util.Set.of("tenant-admin"));
        assertThrows(IllegalStateException.class, () -> config.ledgerBffSettings(properties));
        properties.setRecoveryErasureEnabled(true);
        var settings = config.ledgerBffSettings(properties);
        assertEquals(java.util.Set.of("tenant-admin"), settings.compactApps());
        properties.setCompactBffApps(java.util.Set.of("unknown"));
        assertThrows(IllegalArgumentException.class, () -> config.ledgerBffSettings(properties));
    }

    static Stream<Arguments> modes() {
        return Stream.of("dev", "test", "prod").flatMap(profile -> Stream.of(LedgerStorageMode.values()).map(mode -> Arguments.of(profile, mode)));
    }
    @ParameterizedTest @MethodSource("modes")
    void normalProfilesPassTheSelectedModeWithoutInitializing(String profile, LedgerStorageMode mode) {
        var environment = new MockEnvironment(); environment.setActiveProfiles(profile);
        var storage = new SecurityLedgerStorageProperties(); storage.setStorageMode(mode);
        var jdbc = mock(JdbcTemplate.class);
        try (var guards = mockConstruction(LedgerStorageGuard.class, (guard, context) -> assertSame(mode, context.arguments().get(1)));
             var stores = mockConstruction(JdbcSecurityLedger.class)) {
            var result = new SecurityLedgerConfiguration().securityLedger(jdbc, mock(PlatformTransactionManager.class),
                    mock(LedgerCryptography.class), new LedgerProperties(), storage, environment);
            assertEquals(1, guards.constructed().size()); assertSame(stores.constructed().getFirst(), result);
            verify(result).transaction(any());
            verify(result, never()).initializeEmpty(); verify(result, never()).promotePrepared();
            verifyNoInteractions(jdbc);
        }
    }
    @Test void testOptionsCannotOverrideNormalProfileOrSelectedGrMode() {
        var storage = new SecurityLedgerStorageProperties(); storage.setStorageMode(LedgerStorageMode.GROUP_REPLICATION);
        var properties = new LedgerProperties(); properties.setIsolatedStandaloneTest(true);
        var jdbc = mock(JdbcTemplate.class);
        var environment = new MockEnvironment(); environment.setActiveProfiles("prod");
        assertThrows(IllegalStateException.class, () -> new SecurityLedgerConfiguration().securityLedger(
                jdbc, mock(PlatformTransactionManager.class), mock(LedgerCryptography.class), properties, storage, environment));
        environment.setActiveProfiles("ledger-isolated-test");
        assertThrows(IllegalStateException.class, () -> new SecurityLedgerConfiguration().securityLedger(
                jdbc, mock(PlatformTransactionManager.class), mock(LedgerCryptography.class), properties, storage, environment));
        verifyNoInteractions(jdbc);
    }
}
