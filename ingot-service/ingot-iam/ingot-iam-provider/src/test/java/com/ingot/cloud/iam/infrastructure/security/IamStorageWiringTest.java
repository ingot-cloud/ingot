package com.ingot.cloud.iam.infrastructure.security;

import java.util.stream.Stream;
import com.ingot.framework.commons.model.security.LedgerStorageMode;
import com.ingot.framework.security.oauth2.server.authorization.SecurityLedgerStorageProperties;
import com.ingot.framework.security.oauth2.server.authorization.SecurityMutationPeerProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * <p>验证IAM实际装配在全部profile使用显式拓扑并保留就绪检查，不执行DDL。</p>
 * @author jy
 * @since 1.0.0
 */
class IamStorageWiringTest {
    static Stream<Arguments> modes() {
        return Stream.of("dev", "test", "prod").flatMap(profile -> Stream.of(LedgerStorageMode.values()).map(mode -> Arguments.of(profile, mode)));
    }
    @ParameterizedTest @MethodSource("modes")
    void normalProfilesPassTheSelectedMode(String profile, LedgerStorageMode mode) {
        var environment = new MockEnvironment(); environment.setActiveProfiles(profile);
        var storage = new SecurityLedgerStorageProperties(); storage.setStorageMode(mode);
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(0L);
        try (var guards = mockConstruction(IamMutationStorageGuard.class, (guard, context) -> assertSame(mode, context.arguments().get(1)))) {
            var result = new IamSecurityMutationConfiguration().iamMutationStorageGuard(jdbc, new SecurityMutationPeerProperties(), storage, environment);
            assertSame(guards.constructed().getFirst(), result); verify(result).verify();
            verify(jdbc).queryForObject("SELECT COUNT(*) FROM iam_security_mutation WHERE 1=0", Long.class);
            verifyNoMoreInteractions(jdbc);
        }
    }
    @Test void testFlagCannotTurnSelectedGrIntoStandalone() {
        var environment = new MockEnvironment(); environment.setActiveProfiles("ledger-isolated-test");
        var storage = new SecurityLedgerStorageProperties(); storage.setStorageMode(LedgerStorageMode.GROUP_REPLICATION);
        var peer = new SecurityMutationPeerProperties(); peer.setIsolatedStandaloneTest(true);
        var jdbc = mock(JdbcTemplate.class);
        assertThrows(IllegalStateException.class, () -> new IamSecurityMutationConfiguration().iamMutationStorageGuard(jdbc, peer, storage, environment));
        verifyNoInteractions(jdbc);
    }
}
