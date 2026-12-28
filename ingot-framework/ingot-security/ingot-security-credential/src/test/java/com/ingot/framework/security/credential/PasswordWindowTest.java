package com.ingot.framework.security.credential;

import com.ingot.framework.security.credential.service.PasswordWindow;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>确定性 UTC 边界与策略变更。</p>
 * @author jy
 * @since 1.0.0
 */
class PasswordWindowTest {
    @Test void stricterDeadlineIncludesEqualityAndPreservesForceWhenDisabled() {
        var changed = Instant.parse("2025-11-15T06:30:00.000001Z");
        var expiry = changed.plus(72, ChronoUnit.HOURS);
        var window = new PasswordWindow(72, 1, 0, 3);
        var last = window.at(changed, true, expiry.minusNanos(1));
        assertTrue(last.expired());
        assertFalse(last.initialExpired());
        assertEquals(expiry, last.cutoff());
        assertTrue(window.at(changed, true, expiry).initialExpired());
        assertFalse(window.at(changed, false, expiry).initialExpired());
        assertFalse(new PasswordWindow(0, 0, 7, 0).at(changed, true, expiry).initialExpired());
        assertTrue(new PasswordWindow(72, -1, 7, 0).at(changed, true, expiry).initialExpired());
        assertThrows(IllegalStateException.class, () -> window.at(null, true, expiry));
    }

    @Test void warningsAndPolicyShorteningUseTheActualPasswordDate() {
        var changed = Instant.EPOCH;
        var now = changed.plus(30, ChronoUnit.DAYS);
        var shortPolicy = new PasswordWindow(72, 30, 7, 0);
        var longPolicy = new PasswordWindow(72, 90, 7, 32);
        assertFalse(longPolicy.at(changed, false, now).expired());
        assertTrue(shortPolicy.at(changed, false, now).expired());
        assertFalse(shortPolicy.at(changed, false, now).warning());
        assertFalse(new PasswordWindow(72, 0, 7, 0).at(changed, false, now).expired());
        var warning = shortPolicy.at(changed, false, now.minus(7, ChronoUnit.DAYS));
        assertTrue(warning.warning());
        assertEquals(7, warning.daysLeft());
        assertNotEquals(shortPolicy.version(), longPolicy.version());
        assertThrows(IllegalStateException.class, () -> new PasswordWindow(72, 30, 7, 33));
        assertThrows(IllegalStateException.class, () -> new PasswordWindow(72, 30, 7, -1));
    }
}
