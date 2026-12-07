package com.ingot.cloud.auth.ledger;

import java.util.Map;
import com.ingot.framework.commons.model.security.LedgerStorageMode;
import com.ingot.framework.security.oauth2.server.authorization.SecurityLedgerStorageProperties;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>只校验离线工具的模式输入，不调用main、不连接数据库或执行维护命令。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerAdministrationStorageModeTest {
    @Test void explicitModesMatchApplicationValues() {
        for (var mode : LedgerStorageMode.values()) assertSame(mode, LedgerAdministration.storageMode(
                Map.of(SecurityLedgerStorageProperties.STORAGE_MODE_ENV, mode.getValue())));
    }
    @Test void missingBlankAndUnknownModesCannotStartMaintenance() {
        assertThrows(IllegalArgumentException.class, () -> LedgerAdministration.storageMode(Map.of()));
        for (String value : new String[]{"", " ", "auto", "STANDALONE", "GR", "group_replication"})
            assertThrows(IllegalArgumentException.class, () -> LedgerAdministration.storageMode(Map.of(
                    SecurityLedgerStorageProperties.STORAGE_MODE_ENV, value)));
    }
}
