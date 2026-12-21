package com.ingot.cloud.iam.application.asset;

import java.math.BigInteger;
import java.util.*;
import java.util.stream.Collectors;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.cloud.iam.application.authorization.IamAccess;
import com.ingot.cloud.iam.application.authorization.read.IamReadRequestContext;
import com.ingot.cloud.iam.application.authorization.evaluation.ResourceScopeAccessService;
import com.ingot.cloud.iam.application.session.SessionService;
import com.ingot.cloud.iam.infrastructure.persistence.ObjectScopeSql;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.*;
import com.ingot.framework.commons.model.iam.*;
import com.ingot.framework.file.ImageUse;
import com.ingot.framework.file.FileActor;
import com.ingot.framework.file.SourceImages;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * <p>按实时对象范围与字段可见性批量复核。本人资料仅限当前业务身份。</p>
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class IamSourceImages implements SourceImages {
    private final IamImageUploadAccess writes;
    private final IamAccess access;
    private final ResourceScopeAccessService scopes;
    private final MemberAvatarAccess avatars;
    private final SessionService session;
    private final org.springframework.beans.factory.ObjectProvider<com.ingot.framework.download.DownloadCenter> downloads;

    @Override @Transactional(readOnly=true)
    public Read read(Actor actor,List<Item> items,boolean management,boolean download) {
        var end=FileActor.until();
        if (download) {
            var task=downloadTask(actor,items);
            if (task==null || task.expiresAt()==null) return new Read(Set.of(),end);
            return new Read(Set.of(items.getFirst().refId()),task.expiresAt().isBefore(end)?task.expiresAt():end);
        }
        if (management && (items.isEmpty() || !Set.of(ImageUse.APPLICATION,ImageUse.PLATFORM_MEMBER,ImageUse.TENANT)
                .contains(items.getFirst().resource()))) return new Read(Set.of(),end);
        return IamReadRequestContext.fileRead(() -> new Read(project(actor,items,management),
                IamReadRequestContext.fileUntil(end)));
    }

    @Override public Set<String> downloads(Actor actor,List<Item> items) {
        return downloadTask(actor,items)==null?Set.of():Set.of(items.getFirst().refId());
    }

    private com.ingot.framework.commons.model.download.DownloadTask downloadTask(Actor actor,List<Item> items) {
        if (!"TENANT".equals(actor.domain()) || items.size()!=1) return null;
        var item=items.getFirst();
        if (!actor.tenant().equals(item.resourceTenantId())) return null;
        var owner=new com.ingot.framework.download.DownloadOwner(AuthorizationDomain.TENANT,
                Long.valueOf(actor.tenant()),Long.parseLong(actor.member()));
        try {
            var task=downloads.getObject().get(owner,Long.parseLong(item.targetId()));
            if (task.fileRef()!=null && task.fileRef().refId().equals(item.refId())) return task;
        } catch (com.ingot.framework.download.DownloadCenterException missing) {
            return null;
        }
        return null;
    }

    private final IamPlatformMemberMapper platformMembers;
    private final IamTenantMemberMapper tenantMembers;
    private final IamTenantMapper tenants;
    private final IamApplicationMapper applications;

    private final FileManagementAccess management;

    @Override public List<com.ingot.cloud.file.api.FileManagement.Result> management(
            com.ingot.cloud.file.api.FileManagement.Check check) {
        return management.check(check);
    }

    @Override @Transactional(readOnly=true)
    public List<Scope> metadata(String resource,String action,Set<String> tenants) {
        return IamReadRequestContext.fileRead(() -> {
            var rules=metadataFor(resource,action,tenants);
            if (rules.isEmpty()) return rules;
            var until=IamReadRequestContext.fileUntil(FileActor.until());
            return rules.stream().map(r->new Scope(r.resource(),r.tenantIds(),r.fields(),r.searchableFields(),
                    until,r.writable())).toList();
        });
    }

    private List<Scope> metadataFor(String resource,String action,Set<String> tenants) {
        // 租户成员与个人导出没有平台代管能力。组织 Logo 逐组织求交。
        var identity=access.requireCurrent().context();
        if (tenants!=null && ImageUse.TENANT.equals(resource)
                && access.allows(identity.domain(),IamAction.PLATFORM_TENANT_READ,false)) {
            var range=scopes.objectsForExecution(identity,IamAction.PLATFORM_TENANT_READ);
            var ids=tenants.stream().filter(t->ObjectScopeSql.matches(range,Long.parseLong(t))).collect(Collectors.toSet());
            var writable=new HashSet<String>();
            if (access.allows(identity.domain(),IamAction.PLATFORM_TENANT_UPDATE,false)) {
                var changes=scopes.objectsForExecution(identity,IamAction.PLATFORM_TENANT_UPDATE);
                for (var id:ids) if (ObjectScopeSql.matches(changes,Long.parseLong(id))) writable.add(id);
            }
            ids.removeAll(writable);
            var rules=new ArrayList<Scope>();
            if (!writable.isEmpty()) rules.add(new Scope(resource,writable,Set.of(),Set.of(),null,true));
            if (!ids.isEmpty() && !Scope.requiresWrite(action)) rules.add(new Scope(resource,ids,Set.of(),Set.of()));
            return rules;
        }
        if (tenants!=null) return List.of();
        boolean writable;
        if (ImageUse.PLATFORM_MEMBER.equals(resource) && avatars.directory(identity)) {
            writable=avatars.directory(identity,true);
        } else if (ImageUse.APPLICATION.equals(resource) && access.allows(identity.domain(),IamAction.PLATFORM_APPLICATION_READ,false)
                && scopes.objectsForExecution(identity,IamAction.PLATFORM_APPLICATION_READ).coversAll()) {
            writable=access.allows(identity.domain(),IamAction.PLATFORM_APPLICATION_UPDATE,false)
                    && scopes.objectsForExecution(identity,IamAction.PLATFORM_APPLICATION_UPDATE).coversAll();
        } else return List.of();
        if (!writable && Scope.requiresWrite(action)) return List.of();
        return List.of(new Scope(resource,null,Set.of(),Set.of(),null,writable));
    }

    @Override @Transactional(readOnly=true)
    public Set<String> managed(Actor actor,List<Item> items) {
        // 已核对平台独立权限，再按来源字段重新校验。租户成员和导出不提供代读。
        if (items.isEmpty() || !Set.of(ImageUse.APPLICATION,ImageUse.PLATFORM_MEMBER,ImageUse.TENANT)
                .contains(items.getFirst().resource())) return Set.of();
        return IamReadRequestContext.fileRead(() -> project(actor,items,true));
    }

    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Override public boolean artifactTerminal(String upload,com.fasterxml.jackson.databind.JsonNode probe) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM iam_download_task WHERE id=? AND operation_id=?
                AND (upload_id=? OR upload_id IS NULL AND status='FAILED')
                AND (status='FAILED' AND task_version>=2 OR status='EXPIRED' AND task_version>=4)
                """,Integer.class,Long.parseLong(probe.required("taskId").asText()),
                probe.required("operationId").asText(),upload)==1;
    }

    @Override public String source() { return "iam"; }

    @Override @Transactional(readOnly=true)
    public java.time.Instant checkUpload(ImageUse use, String target) {
        return IamReadRequestContext.fileRead(() -> {
            requireWrite(use, target);
            return IamReadRequestContext.fileUntil(FileActor.until());
        });
    }

    @Override public void requireWrite(ImageUse use,String target) {
        writes.require(use.purpose(),target);
    }

    @Override public void requireOperation(ImageUse use,String target,com.ingot.framework.file.FileBindings.Operation operation) {
        if (use.purpose()==ImageUploadPurpose.TENANT_MEMBER_REJOIN && "COMMITTED".equals(operation.state())) {
            // 已提交的重新加入对象不再处于 REMOVED，查单复核创建资格和当前读取范围。
            var current=access.require(AuthorizationDomain.TENANT,IamAction.TENANT_MEMBER_CREATE);
            scopes.requireVisibleMember(current.context(),IamAction.TENANT_MEMBER_READ,Long.parseLong(target));
        } else requireWrite(use,target);
    }

    @Override @Transactional(readOnly=true)
    public Set<String> visible(Actor actor,List<Item> items) {
        return IamReadRequestContext.fileRead(() -> project(actor,items,false));
    }

    private Set<String> project(Actor actor,List<Item> items,boolean managed) {
        var identity=access.requireCurrent().context();
        boolean platform=identity.domain()==AuthorizationDomain.PLATFORM;
        if (!identity.memberId().equals(actor.member()) || !Objects.equals(identity.tenantId(),actor.tenant())
                || !identity.accountId().equals(actor.account()) || !identity.domain().name().equals(actor.domain()))
            return Set.of();
        String resource=items.getFirst().resource();
        if (items.stream().anyMatch(i->!resource.equals(i.resource()))) return Set.of();
        var ids=items.stream().map(i->new BigInteger(i.targetId())).distinct().toList();
        Map<String,String> actual=new HashMap<>();
        switch (resource) {
            case ImageUse.PLATFORM_MEMBER, ImageUse.TENANT_MEMBER -> {
                if (platform!=ImageUse.PLATFORM_MEMBER.equals(resource)) return Set.of();
                var candidates=new HashSet<>(avatars.visible(identity,ids));
                if (!managed && ids.contains(new BigInteger(actor.member()))) candidates.add(new BigInteger(actor.member()));
                if (candidates.isEmpty()) return Set.of();
                if (platform) {
                    for (var row:platformMembers.avatarReferences(candidates)) if (candidates.contains(row.getId())) actual.put(row.getId().toString(),row.getAvatar());
                } else {
                    for (var row:tenantMembers.avatarReferences(new BigInteger(actor.tenant()),candidates))
                        if (candidates.contains(row.getId()) && actor.tenant().equals(row.getTenantId().toString())) actual.put(row.getId().toString(),row.getAvatar());
                }
            }
            case ImageUse.TENANT -> {
                if (platform) {
                    var action=IamAction.PLATFORM_TENANT_READ;
                    access.require(identity.domain(),action);
                    var range=scopes.objectsForExecution(identity,action);
                    for (var row:tenants.selectByIds(ids)) if (ObjectScopeSql.matches(range,row.getId().longValueExact()))
                        actual.put(row.getId().toString(),row.getAvatar());
                } else {
                    var row=tenants.selectById(new BigInteger(actor.tenant()));
                    if (row!=null) actual.put(actor.tenant(),row.getAvatar());
                }
            }
            case ImageUse.APPLICATION -> {
                if (!managed) for (var app:session.bootstrap().applications()) actual.put(app.id(),app.icon());
                if (platform && access.allows(identity.domain(),IamAction.PLATFORM_APPLICATION_READ,false)) {
                    var range=scopes.objectsForExecution(identity,IamAction.PLATFORM_APPLICATION_READ);
                    for (var row:applications.selectByIds(ids)) if (ObjectScopeSql.matches(range,row.getId().longValueExact()))
                        actual.put(row.getId().toString(),row.getIcon());
                }
            }
            default -> { return Set.of(); }
        }
        return items.stream().filter(i->i.refId().equals(actual.get(i.targetId())))
                .map(Item::refId).collect(Collectors.toSet());
    }

}
