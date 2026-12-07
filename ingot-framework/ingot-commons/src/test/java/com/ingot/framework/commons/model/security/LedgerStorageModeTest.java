package com.ingot.framework.commons.model.security;

import com.baomidou.mybatisplus.core.handlers.CompositeEnumTypeHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证部署字面量、JSON与MyBatis共享同一枚举契约。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerStorageModeTest {
    @Test void stableValuesRoundTripThroughJsonAndMybatis() throws Exception {
        var mapper = new ObjectMapper();
        for (var mode : LedgerStorageMode.values()) {
            assertEquals('"' + mode.getValue() + '"', mapper.writeValueAsString(mode));
            assertSame(mode, mapper.readValue(mapper.writeValueAsString(mode), LedgerStorageMode.class));
        }
        assertEquals(LedgerStorageMode.VALUE_STANDALONE, LedgerStorageMode.STANDALONE.getValue());
        assertEquals(LedgerStorageMode.VALUE_GROUP_REPLICATION, LedgerStorageMode.GROUP_REPLICATION.getValue());
        assertDoesNotThrow(() -> new CompositeEnumTypeHandler<>(LedgerStorageMode.class));
    }
    @Test void unknownValuesCannotSelectAnotherMode() {
        assertNull(LedgerStorageMode.getEnum(null));
        for (String value : new String[]{"", "auto", "GR", "STANDALONE", "group_replication"})
            assertThrows(IllegalArgumentException.class, () -> LedgerStorageMode.getEnum(value));
    }
}
