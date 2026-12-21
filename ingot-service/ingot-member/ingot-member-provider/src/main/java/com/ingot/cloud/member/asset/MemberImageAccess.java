package com.ingot.cloud.member.asset;

import com.ingot.cloud.member.authorization.MemberGlobalAccess;
import com.ingot.cloud.member.service.domain.MemberUserService;
import com.ingot.cloud.member.service.domain.MemberUserTenantService;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.commons.model.iam.ImageUploadPurpose;
import com.ingot.framework.commons.model.iam.MemberAdminResources;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.file.*;
import com.ingot.cloud.file.api.FileProtocol.*;
import java.util.*;
import com.ingot.cloud.member.api.model.domain.MemberUser;
import com.ingot.framework.security.core.context.SecurityAuthContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * <p>区分平台代管 App 用户头像与 App 用户本人头像的授权边界。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@org.springframework.context.annotation.Import(FileIamChannel.Registration.class)
@RequiredArgsConstructor
public class MemberImageAccess implements SourceImages {
    private final MemberGlobalAccess access;
    private final MemberUserService users;
    private final MemberUserTenantService tenants;

    @Override public AppStatus appStatus() {
        var user = SecurityAuthContext.getUser();
        if (user == null || user.getId() == null || !UserTypeEnum.APP.getValue().equals(user.getUserType()))
            throw new SecurityException();
        var member = users.getById(user.getId());
        if (member == null || Boolean.FALSE.equals(member.getEnabled())) return AppStatus.INVALID;
        if (member.getEnabled() == null || member.getLocked() == null || member.getMustChangePwd() == null)
            throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
        if (member.getLocked()) return AppStatus.LOCKED;
        if (member.getMustChangePwd()) return AppStatus.CHANGE_PASSWORD;
        Long tenant = user.getTenantId();
        if (tenant == null || tenants.loginTenants(user.getId(), tenant).isEmpty()) return AppStatus.NO_TENANT;
        return AppStatus.ACTIVE;
    }

    /** 恢复可信的 App 用户身份。 */
    public long requireAppUser() {
        var user = SecurityAuthContext.getUser();
        if (user == null || user.getId() == null || !UserTypeEnum.APP.getValue().equals(user.getUserType())
                || appStatus() != AppStatus.ACTIVE) throw new BizException(IamReasonCode.ACTION_DENIED);
        return user.getId();
    }

    @Override public List<com.ingot.cloud.file.api.FileProtocol.Scope> metadata(String resource,String action,Set<String> tenants) {
        if (tenants!=null || !ImageUse.USER.equals(resource)) return List.of();
        var until=earlier(FileActor.until(),access.requireDecision(MemberAdminResources.USER,
                MemberAdminResources.USER_QUERY,true).expiresAt());
        boolean writable=true;
        try {
            until=earlier(until,access.requireDecision(MemberAdminResources.USER,
                    MemberAdminResources.USER_UPDATE,true).expiresAt());
        } catch (com.ingot.framework.commons.error.BizException denied) {
            if (com.ingot.cloud.file.api.FileProtocol.Scope.requiresWrite(action)) throw denied;
            writable=false;
        }
        return List.of(new com.ingot.cloud.file.api.FileProtocol.Scope(resource,null,Set.of(),Set.of(),until,writable));
    }

    @Override public Set<String> managed(Actor actor,List<Item> items) {
        return "PLATFORM".equals(actor.domain())?visible(actor,items):Set.of();
    }

    @Override public String source() { return "member"; }

    @Override public void requireWrite(ImageUse use,String target) {
        writeDecision(use,target);
    }

    @Override public java.time.Instant checkUpload(ImageUse use,String target) {
        var grant=writeDecision(use,target);
        var until=FileActor.until();
        if (use.purpose()==ImageUploadPurpose.APP_SELF_UPDATE) return until;
        if (grant==null || grant.expiresAt()==null) throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
        return earlier(until,grant.expiresAt());
    }

    private com.ingot.framework.commons.model.iam.extension.AuthorizationDecision writeDecision(ImageUse use,String target) {
        return switch (use.purpose()) {
            case APP_USER_CREATE -> access.requireDecision(MemberAdminResources.USER,MemberAdminResources.USER_CREATE,true);
            case APP_USER_UPDATE -> {
                var grant=access.requireDecision(MemberAdminResources.USER,MemberAdminResources.USER_UPDATE,true);
                if (target==null || users.getById(Long.valueOf(target))==null)
                    throw new BizException(IamReasonCode.OBJECT_NOT_FOUND);
                yield grant;
            }
            case APP_SELF_UPDATE -> {
                requireAppUser();
                yield null;
            }
            default -> throw new BizException(IamReasonCode.INVALID_ARGUMENT);
        };
    }

    private static java.time.Instant earlier(java.time.Instant a,java.time.Instant b) {
        return a.isBefore(b)?a:b;
    }

    @Override public Read read(Actor actor,List<Item> items,boolean management,boolean download) {
        var end=FileActor.until();
        if (download || management && !"PLATFORM".equals(actor.domain())) return new Read(Set.of(),end);
        if ("PLATFORM".equals(actor.domain())) {
            var grant=access.requireDecision(MemberAdminResources.USER,MemberAdminResources.USER_QUERY,true);
            return new Read(project(actor,items,false),earlier(end,grant.expiresAt()));
        }
        return new Read(visible(actor,items),end);
    }

    @Override public Set<String> visible(Actor actor,List<Item> items) {
        boolean app="APP".equals(actor.domain());
        if (app) {
            if (!Long.toString(requireAppUser()).equals(actor.account())) return Set.of();
        } else if ("PLATFORM".equals(actor.domain())) {
            access.requireContext(MemberAdminResources.USER,MemberAdminResources.USER_QUERY,true);
        } else return Set.of();
        return project(actor,items,app);
    }

    private Set<String> project(Actor actor,List<Item> items,boolean app) {
        var ids=items.stream().filter(item->ImageUse.USER.equals(item.resource()) && "avatar".equals(item.field()))
                .filter(item->!app || item.targetId().equals(actor.account()))
                .map(i->Long.valueOf(i.targetId())).distinct().toList();
        if (ids.isEmpty()) return Set.of();
        var usersById=new HashMap<String,String>();
        for (MemberUser user:users.listByIds(ids))
            usersById.put(user.getId().toString(),user.getAvatar());
        Set<String> result=new HashSet<>();
        for (Item item:items) {
            if ((!app || item.targetId().equals(actor.account())) && ImageUse.USER.equals(item.resource())
                    && "avatar".equals(item.field()) && item.refId().equals(usersById.get(item.targetId())))
                result.add(item.refId());
        }
        return result;
    }

    /** 新用户的主键由账号注册事务生成，头像列随后在同一事务内写入。 */
    public void bind(ImageUploadPurpose purpose,Long id) {
        String ref=ImageWriteAdvice.bind(purpose,id.toString(),null);
        if (ImageWriteAdvice.supplied() && !users.update(com.baomidou.mybatisplus.core.toolkit.Wrappers
                .<MemberUser>lambdaUpdate().eq(MemberUser::getId,id).set(MemberUser::getAvatar,ref)))
            throw new BizException(IamReasonCode.OBJECT_NOT_FOUND);
    }
}
