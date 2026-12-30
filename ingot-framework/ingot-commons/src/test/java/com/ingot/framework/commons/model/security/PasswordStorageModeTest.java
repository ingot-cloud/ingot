package com.ingot.framework.commons.model.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>两端拒绝旧密码存储模式。</p>
 * @author jy
 * @since 1.0.0
 */
class PasswordStorageModeTest {
    @Test void acceptsOnlyExplicitTarget() {
        assertDoesNotThrow(() -> PasswordStorageMode.requireTarget("TARGET"));
        for (String value : new String[]{null, "", "SHADOW", "MIRROR", "target", " TARGET"}) {
            assertThrows(IllegalArgumentException.class, () -> PasswordStorageMode.requireTarget(value));
        }
    }
}
