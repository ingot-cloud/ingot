package com.ingot.cloud.auth.config;

import com.ingot.cloud.auth.config.AuthFileRoleConfiguration.Role;
import com.ingot.framework.commons.model.bff.FileWork;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 分离实例的入口保护不能依赖调用方声称的服务身份。 */
class AuthFileRoleConfigurationTest {
    private final AuthFileRoleConfiguration config = new AuthFileRoleConfiguration();

    @Test
    void businessRejectsSourceAndNestedRequestsWithoutFilePool() throws Exception {
        Filter guard = config.authFileRoleGuard(Role.BUSINESS, false, false, 5543, 5100, "0.0.0.0", false).getFilter();
        assertEquals(204, status(guard, 5100, "/oauth2/token", false));
        assertEquals(403, status(guard, 5100, "/inner/session-authority/file-session", false));
        assertEquals(403, status(guard, 5100, "/inner/session-authority/access", true));
        assertEquals(204, status(guard, 5100, "/inner/session-authority/access", false));
    }

    @Test
    void fileCanOnlyContinueOnTheMutualTlsConnector() throws Exception {
        Filter guard = config.authFileRoleGuard(Role.FILE, true, true, 5543, 5100, "127.0.0.1", false).getFilter();
        assertEquals(403, status(guard, 5100, "/oauth2/token", false));
        assertEquals(403, status(guard, 5100, "/inner/session-authority/file-session", true));
        assertEquals(204, status(guard, 5543, "/inner/session-authority/file-session", true));
    }

    @Test
    void rejectAmbiguousOrMissingPlacement() {
        assertThrows(IllegalStateException.class,
                () -> config.authFileRoleGuard(Role.FILE, true, true, 5543, 5100, "127.0.0.1", true));
        assertThrows(IllegalStateException.class,
                () -> config.authFileRoleGuard(Role.FILE, true, true, 5543, 5100, "0.0.0.0", false));
        assertThrows(IllegalStateException.class,
                () -> config.authFileRoleGuard(Role.FILE, true, true, 5100, 5100, "127.0.0.1", false));
        assertThrows(IllegalStateException.class,
                () -> config.authFileRoleGuard(Role.FILE, false, true, 5543, 5100, "127.0.0.1", false));
        assertThrows(IllegalStateException.class,
                () -> config.authFileRoleGuard(Role.BUSINESS, true, false, 5543, 5100, "0.0.0.0", false));
        assertThrows(IllegalStateException.class,
                () -> config.authFileRoleGuard(Role.FILE, true, false, 5543, 5100, "127.0.0.1", false));
    }

    private int status(Filter guard, int port, String path, boolean nested) throws Exception {
        var request = new MockHttpServletRequest("POST", path);
        request.setLocalPort(port);
        request.setServletPath(path);
        if (nested) request.addHeader(FileWork.DEADLINE, "1");
        var response = new MockHttpServletResponse();
        guard.doFilter(request, response, (req, res) -> response.setStatus(204));
        return response.getStatus();
    }
}
