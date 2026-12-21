package com.ingot.cloud.member.service.domain.impl;

import java.util.List;
import java.util.Set;

import com.ingot.cloud.iam.api.rpc.RemoteIamTenantDetailsService;
import com.ingot.cloud.member.api.model.domain.MemberUserTenant;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.common.TenantMainDTO;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.commons.model.security.TenantDetailsResponse;
import com.ingot.framework.commons.model.support.R;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>会员候选只能来自本人关系与 IAM 有效组织的交集。</p>
 * @author jy
 * @since 1.0.0
 */
class MemberLoginTenantsTest {
    private final RemoteIamTenantDetailsService iam = mock(RemoteIamTenantDetailsService.class);
    private final MemberUserTenantServiceImpl service = spy(new MemberUserTenantServiceImpl(iam, null));

    @Test
    void resolvesAllCandidatesInOneBatchAndRejectsUnrelatedIds() {
        doReturn(List.of(joined(7, 1), joined(7, 2), joined(7, 2), joined(8, 3), joined(7, 0)))
                .when(service).getUserOrgs(7L);
        assertTrue(service.loginTenants(7L, 3L).isEmpty());
        verifyNoInteractions(iam);
        var active = new TenantMainDTO();
        active.setId("1");
        var other = new TenantMainDTO();
        other.setId("3");
        var response = new TenantDetailsResponse();
        response.setAllows(List.of(active, other));
        when(iam.getTenantByIds(anyList())).thenReturn(R.ok(response));

        assertEquals(List.of(active), service.loginTenants(7L, null));
        verify(iam).getTenantByIds(argThat(ids -> ids.size() == 2 && Set.copyOf(ids).equals(Set.of(1L, 2L))));
        verifyNoMoreInteractions(iam);
    }

    @Test
    void cannotTreatMissingOrFailedDecisionAsRevocation() {
        doReturn(List.of(joined(7, 1), joined(7, 2))).when(service).getUserOrgs(7L);
        when(iam.getTenantByIds(List.of(2L))).thenReturn(R.ok(new TenantDetailsResponse()))
                .thenThrow(new IllegalStateException());
        for (int attempt = 0; attempt < 2; attempt++) {
            var failure = assertThrows(BizException.class, () -> service.loginTenants(7L, 2L));
            assertEquals(IamReasonCode.AUTHORIZATION_UNAVAILABLE.getCode(), failure.getCode());
        }
    }

    private MemberUserTenant joined(long user, long tenant) {
        var link = new MemberUserTenant();
        link.setUserId(user);
        link.setTenantId(tenant);
        return link;
    }
}
