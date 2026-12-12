package com.ingot.framework.data.mybatis.scope.authorization;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.ingot.cloud.iam.api.model.dto.authorization.AuthorizationSnapshotDTO;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.core.userdetails.InUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * <p>同号会员与管理账号不能共享 IAM 权限快照。</p>
 * @author jy
 * @since 1.0.0
 */
class AuthorizationSnapshotFilterTest {
    private final AuthorizationSnapshotAccess access = mock(AuthorizationSnapshotAccess.class);
    private final AuthorizationSnapshotFilter filter = new AuthorizationSnapshotFilter(access);

    @AfterEach
    void clean() {
        SecurityContextHolder.clearContext();
        AuthorizationSnapshotHolder.clear();
    }

    @Test
    void appKeepsItsOwnAuthoritiesWithoutLookingUpIamAccount() throws Exception {
        var token = authenticate(UserTypeEnum.APP);
        var chain = mock(jakarta.servlet.FilterChain.class);
        var request = new MockHttpServletRequest("GET", "/v1/app/user");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        verify(chain).doFilter(request, response);
        verifyNoInteractions(access);
        assertSame(token, SecurityContextHolder.getContext().getAuthentication());
        assertNull(AuthorizationSnapshotHolder.get());
    }

    @Test
    void legacyAdminStillRequiresSnapshotAndClearsItAfterward() throws Exception {
        authenticate(UserTypeEnum.ADMIN);
        var snapshot = new AuthorizationSnapshotDTO();
        when(access.require(23L, 7L)).thenReturn(snapshot);
        filter.doFilter(new MockHttpServletRequest("GET", "/v1/test"), new MockHttpServletResponse(),
                (req, res) -> assertSame(snapshot, AuthorizationSnapshotHolder.get()));
        verify(access).require(23L, 7L);
        assertNull(AuthorizationSnapshotHolder.get());
    }

    private TestingAuthenticationToken authenticate(UserTypeEnum type) {
        var user = mock(InUser.class);
        when(user.getId()).thenReturn(7L);
        when(user.getTenantId()).thenReturn(23L);
        when(user.getUserType()).thenReturn(type.getValue());
        var token = new TestingAuthenticationToken(user, null, "role_member_user");
        SecurityContextHolder.getContext().setAuthentication(token);
        return token;
    }
}
