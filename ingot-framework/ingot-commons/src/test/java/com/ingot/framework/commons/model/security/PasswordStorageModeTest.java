package com.ingot.framework.commons.model.security;

import com.baomidou.mybatisplus.core.handlers.CompositeEnumTypeHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>两端必须按同一个阶段选择读写路径。</p>
 * @author jy
 * @since 1.0.0
 */
class PasswordStorageModeTest {
    @ParameterizedTest
    @CsvSource({"SHADOW,true,true", "MIRROR,false,true", "TARGET,false,false"})
    void switchReadingBeforeRetiringLegacyWrites(String text, boolean read, boolean write) throws Exception {
        var mapper = new ObjectMapper();
        var mode = PasswordStorageMode.getEnum(text);
        assertEquals('"' + text + '"', mapper.writeValueAsString(mode));
        assertSame(mode, mapper.readValue(mapper.writeValueAsString(mode), PasswordStorageMode.class));
        assertEquals(read, mode.legacyAdmission());
        assertEquals(write, mode.mirrorLegacy());
        assertDoesNotThrow(() -> new CompositeEnumTypeHandler<>(PasswordStorageMode.class));
    }

    @Test void rejectedTextCannotEnableOrDisableCompatibility() {
        assertNull(PasswordStorageMode.getEnum(null));
        for (String value : new String[]{"", "legacy", "target", "MIRROR ", " SHADOW"}) {
            assertThrows(IllegalArgumentException.class, () -> PasswordStorageMode.getEnum(value));
        }
    }
}
