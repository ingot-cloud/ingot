package com.ingot.cloud.member.asset;

import java.util.*;

import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.cloud.member.api.model.domain.MemberUser;
import com.ingot.cloud.member.authorization.MemberGlobalAccess;
import com.ingot.cloud.member.service.domain.MemberUserService;
import com.ingot.cloud.member.service.domain.MemberUserTenantService;
import com.ingot.framework.commons.model.common.TenantMainDTO;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.MemberAdminResources;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.file.ImageUse;
import com.ingot.framework.security.core.context.SecurityAuthContext;
import com.ingot.framework.security.core.userdetails.InUser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>会员头像批量取数和 App 本人身份边界。</p>
 * @author jy
 * @since 1.0.0
 */
class MemberImageAccessTest {
    private final MemberGlobalAccess policy=mock(MemberGlobalAccess.class);
    private final MemberUserService users=mock(MemberUserService.class);
    private final MemberUserTenantService tenants = mock(MemberUserTenantService.class);
    private final MemberImageAccess source = new MemberImageAccess(policy, users, tenants);

    private MemberUser member(long id) {
        var row=new MemberUser();
        row.setId(id);
        row.setEnabled(true);
        row.setLocked(false);
        row.setMustChangePwd(false);
        row.setAvatar(UUID.randomUUID().toString());
        return row;
    }

    private Item item(MemberUser row) {
        return new Item(row.getAvatar(),UUID.randomUUID().toString(),ImageUse.USER,null,
                row.getId().toString(),"avatar",1);
    }

    @Test void uploadUsesCurrentMemberActionCutoff() {
        var grant=mock(com.ingot.framework.commons.model.iam.extension.AuthorizationDecision.class);
        var end=java.time.Instant.now().plusSeconds(3);
        when(grant.expiresAt()).thenReturn(end);
        when(policy.requireDecision(MemberAdminResources.USER,MemberAdminResources.USER_UPDATE,true)).thenReturn(grant);
        when(users.getById(5L)).thenReturn(member(5));
        try (var actor=mockStatic(com.ingot.framework.file.FileActor.class)) {
            actor.when(com.ingot.framework.file.FileActor::until).thenReturn(end.plusSeconds(12));
            var use=ImageUse.of(com.ingot.framework.commons.model.iam.ImageUploadPurpose.APP_USER_UPDATE);
            assertEquals(end,source.checkUpload(use,"5"));
            when(grant.expiresAt()).thenReturn(null);
            assertThrows(BizException.class,()->source.checkUpload(use,"5"));
        }
    }

    @Test void queryCannotSubstituteForFreshUserUpdate() {
        try (var actor=mockStatic(com.ingot.framework.file.FileActor.class)) {
            var end=java.time.Instant.now().plusSeconds(2);
            actor.when(com.ingot.framework.file.FileActor::until).thenReturn(end.plusSeconds(5));
            var grant=mock(com.ingot.framework.commons.model.iam.extension.AuthorizationDecision.class);
            when(grant.expiresAt()).thenReturn(end);
            when(policy.requireDecision(MemberAdminResources.USER,MemberAdminResources.USER_QUERY,true)).thenReturn(grant);
            when(policy.requireDecision(MemberAdminResources.USER,MemberAdminResources.USER_UPDATE,true))
                    .thenThrow(new BizException(com.ingot.framework.commons.model.iam.IamReasonCode.ACTION_DENIED));
            var rule=source.metadata(ImageUse.USER,"LIST",null).getFirst();
            assertFalse(rule.writable());
            assertEquals(end,rule.until());
            assertThrows(BizException.class,()->source.metadata(ImageUse.USER,"RESTORE",null));
            assertTrue(source.metadata(ImageUse.USER,"DETAIL",Set.of("42")).isEmpty());
            verify(policy,times(2)).requireDecision(MemberAdminResources.USER,MemberAdminResources.USER_QUERY,true);
        }
    }

    @Test void platformBatchesFiftyAndRechecksChangedReferences() {
        var actor=new Actor("PLATFORM",null,"1","2","ADMIN","web");
        var members=java.util.stream.LongStream.rangeClosed(1,50).mapToObj(this::member).toList();
        var items=members.stream().map(this::item).toList();
        var ids=members.stream().map(MemberUser::getId).toList();
        when(users.listByIds(ids)).thenReturn(members);
        assertEquals(50,source.visible(actor,items).size());
        members.getFirst().setAvatar(null);
        assertEquals(49,source.visible(actor,items).size());
        verify(policy,times(2)).requireContext(MemberAdminResources.USER,MemberAdminResources.USER_QUERY,true);
        verify(users,times(2)).listByIds(ids);
        verifyNoMoreInteractions(users);
    }

    @Test void appOnlyFetchesCurrentUserAndDeniesLockedIdentity() {
        var current=member(5);
        var actor=new Actor("APP","9","5","5",UserTypeEnum.APP.getValue(),"app");
        var principal=mock(InUser.class);
        when(principal.getId()).thenReturn(5L);
        when(principal.getTenantId()).thenReturn(9L);
        var tenant = new TenantMainDTO();
        tenant.setId("9");
        when(tenants.loginTenants(5L, 9L)).thenReturn(List.of(tenant)).thenReturn(List.of());
        when(principal.getUserType()).thenReturn(actor.type());
        when(users.getById(5L)).thenReturn(current);
        when(users.listByIds(List.of(5L))).thenReturn(List.of(current));
        var items=List.of(item(current),item(member(6)));
        try (var identity=mockStatic(SecurityAuthContext.class)) {
            identity.when(SecurityAuthContext::getUser).thenReturn(principal);
            assertEquals(Set.of(current.getAvatar()),source.visible(actor,items));
            assertThrows(BizException.class, () -> source.visible(actor, items));
            current.setEnabled(false);
            assertEquals(com.ingot.framework.file.SourceImages.AppStatus.INVALID,source.appStatus());
            current.setEnabled(true);
            current.setLocked(true);
            assertEquals(com.ingot.framework.file.SourceImages.AppStatus.LOCKED,source.appStatus());
            assertThrows(BizException.class,()->source.visible(actor,items));
            verify(users).listByIds(List.of(5L));
            verifyNoInteractions(policy);
        }
    }
}
