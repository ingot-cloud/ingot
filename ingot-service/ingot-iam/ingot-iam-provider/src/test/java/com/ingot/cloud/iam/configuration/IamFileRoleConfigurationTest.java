package com.ingot.cloud.iam.configuration;

import com.ingot.cloud.iam.configuration.IamFileRoleConfiguration.Role;
import com.ingot.framework.commons.model.bff.FileWork;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 分离实例的入口保护不能依赖调用方声称的服务身份。 */
class IamFileRoleConfigurationTest {
    private final IamFileRoleConfiguration config = new IamFileRoleConfiguration();

    @Test
    void businessRejectsSourceAndNestedRequestsWithoutFilePool() throws Exception {
        Filter guard = config.iamFileRoleGuard(Role.BUSINESS, false, true, 5546, 5200, "0.0.0.0", false).getFilter();
        assertEquals(204, status(guard, 5200, "/v1/me/bootstrap", false));
        assertEquals(403, status(guard, 5200, "/inner/file/v1/access/batch", false));
        assertEquals(403, status(guard, 5200, "/inner/authorization/snapshot", true));
        assertEquals(204, status(guard, 5200, "/inner/authorization/snapshot", false));
    }

    @Test
    void fileCanOnlyContinueOnTheMutualTlsConnector() throws Exception {
        Filter guard = config.iamFileRoleGuard(Role.FILE, true, true, 5546, 5200, "127.0.0.1", false).getFilter();
        assertEquals(403, status(guard, 5200, "/v1/me/bootstrap", false));
        assertEquals(403, status(guard, 5200, "/inner/file/v1/access/batch", true));
        assertEquals(204, status(guard, 5546, "/inner/file/v1/access/batch", true));
    }

    @Test
    void rejectAmbiguousOrMissingPlacement() {
        assertThrows(IllegalStateException.class,
                () -> config.iamFileRoleGuard(Role.FILE, true, true, 5546, 5200, "127.0.0.1", true));
        assertThrows(IllegalStateException.class,
                () -> config.iamFileRoleGuard(Role.FILE, true, true, 5546, 5200, "0.0.0.0", false));
        assertThrows(IllegalStateException.class,
                () -> config.iamFileRoleGuard(Role.FILE, true, true, 5200, 5200, "127.0.0.1", false));
        assertThrows(IllegalStateException.class,
                () -> config.iamFileRoleGuard(Role.FILE, false, true, 5546, 5200, "127.0.0.1", false));
        assertThrows(IllegalStateException.class,
                () -> config.iamFileRoleGuard(Role.BUSINESS, true, true, 5546, 5200, "0.0.0.0", false));
        assertThrows(IllegalStateException.class,
                () -> config.iamFileRoleGuard(Role.FILE, true, false, 5546, 5200, "127.0.0.1", false));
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
