package com.ingot.cloud.member.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;

import com.ingot.cloud.member.api.model.domain.MemberUser;
import com.ingot.framework.commons.model.common.TenantMainDTO;
import com.ingot.cloud.member.service.biz.BizUserService;
import com.ingot.cloud.member.service.domain.MemberUserService;
import com.ingot.cloud.member.service.domain.MemberUserTenantService;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.security.UserDetailsRequest;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.account.web.support.AuthContextSupport;
import com.ingot.framework.tenant.TenantContextHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * <p>会员登录仅绑定会员已加入的租户。</p>
 * @author jy
 * @since 1.0.0
 */
@ExtendWith(MockitoExtension.class)
class MemberIdentityTest {
    @Mock MemberUserService users;
    @Mock com.ingot.framework.data.mybatis.crypto.FieldBindings fields;
    @Mock MemberUserTenantService tenants;
    @Mock BizUserService roles;
    @Mock AuthContextSupport account;
    @InjectMocks UsernameIdentityResolver resolver;
    private final UserDetailsRequest request = new UserDetailsRequest();

    @BeforeEach
    void prepare() {
        var user = new MemberUser();
        user.setId(7L);
        user.setEnabled(true);
        user.setUsername("member");
        when(users.getOne(any())).thenReturn(null, user);
        request.setUsername(user.getUsername());
        request.setUserType(UserTypeEnum.APP);
    }

    @Test
    void bindsRequestedTenantAndUsesItsRoles() {
        var tenant = new TenantMainDTO();
        tenant.setId("23");
        when(tenants.loginTenants(7L, 23L)).thenReturn(List.of(tenant));
        when(roles.getUserRoles(7L)).thenAnswer(call -> {
            assertEquals(23L, TenantContextHolder.get());
            return List.of();
        });
        request.setTenant(23L);
        assertEquals(23L, resolver.load(request).getTenant());
        assertNull(TenantContextHolder.get());
    }

    @Test
    void refusesUnrelatedTenantBeforeLoadingPermissions() {
        request.setTenant(42L);
        assertThrows(BizException.class, () -> resolver.load(request));
        verifyNoInteractions(roles, account);
    }

    @Test
    void doesNotInventDefaultTenant() {
        var tenant = new TenantMainDTO();
        tenant.setId("23");
        when(tenants.loginTenants(7L, null)).thenReturn(List.of(tenant));
        var result = resolver.load(request);
        assertNull(result.getTenant());
        assertEquals(List.of(tenant), result.getAllows());
        verifyNoInteractions(roles);
    }
}
