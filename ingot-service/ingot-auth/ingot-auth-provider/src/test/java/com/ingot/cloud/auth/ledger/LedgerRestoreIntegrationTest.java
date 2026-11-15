package com.ingot.cloud.auth.ledger;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>灾备实例轮换不恢复旧身份；真实备份、节点隔离及GR重建另由环境验收验证。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerRestoreIntegrationTest extends LedgerMysqlFixture {
    @Test void freshIncarnationPreservesHistoryButCannotReadOrAdoptIt() {
        ledger.transaction(tx -> {
            assertTrue(tx.insert(LedgerTable.SCOPE, new LedgerEntry("old-account-scope", 0, null, "{}", Map.of(LedgerField.SCOPE_EPOCH, "3", LedgerField.STATUS, LedgerScopeStatus.BLOCKED.getValue()))));
            return null;
        });
        var fresh = store("ledger-restored-authority-0002", true);
        fresh.prepareRestoredIncarnation(INCARNATION);
        assertThrows(org.springframework.dao.DataAccessException.class, () -> ledger.transaction(tx -> null));
        assertThrows(org.springframework.dao.DataAccessException.class, () -> fresh.transaction(tx -> null));
        fresh.promotePrepared();
        assertTrue(fresh.<Boolean>transaction(tx -> tx.read(LedgerTable.SCOPE, "old-account-scope", false).isEmpty()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM auth_security_scope", Integer.class));
    }
    @Test void wrongRestoredIncarnationCannotOverwriteControl() {
        var fresh = store("ledger-restored-authority-0002", true);
        assertThrows(org.springframework.dao.DataAccessException.class, () -> fresh.prepareRestoredIncarnation("incorrect-restored-authority"));
        assertDoesNotThrow(() -> ledger.transaction(tx -> null));
    }
    @Test void restoreCannotReuseOriginalIncarnationOrPromoteTwice() {
        assertThrows(IllegalArgumentException.class, () -> ledger.prepareRestoredIncarnation(INCARNATION));
        assertThrows(org.springframework.dao.DataAccessException.class, ledger::promotePrepared);
    }
}
