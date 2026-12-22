package com.ingot.cloud.iam.application.asset;

import java.time.Instant;
import java.util.*;

import com.ingot.cloud.file.api.FileManagement;
import com.ingot.cloud.file.api.FileManagement.*;
import com.ingot.cloud.iam.application.authorization.evaluation.AuthorizationEvaluator;
import com.ingot.cloud.iam.application.identity.CurrentIdentityService;
import com.ingot.cloud.iam.domain.authorization.AuthorizationView;
import com.ingot.cloud.iam.domain.authorization.ScopeClause;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * <p>平台在线判定。普通准入、直接分配和本次筛选逐项求交。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class FileManagementAccess {
    private static final Set<String> ADMIN_CONFIGURATION=Set.of(
            FileManagement.code(FileManagement.POLICY,"update"),
            FileManagement.code(FileManagement.STORAGE,"create"),
            FileManagement.code(FileManagement.STORAGE,"update"),
            FileManagement.code(FileManagement.STORAGE,"quota"));

    private final CurrentIdentityService current;
    private final AuthorizationEvaluator evaluator;

    /** 在线重验平台身份、系统角色资格与普通角色直接分配，结果以会话期限为上限。 */
    @Transactional(readOnly=true)
    public List<Result> check(Check check) {
        var actor=current.requireDomain(AuthorizationDomain.PLATFORM).context();
        var normal=evaluator.evaluateForExecution(actor,true);
        var direct=evaluator.explicitPlatformGrants(actor);
        if (check.actions()==null || check.actions().isEmpty() || check.actions().size()>32
                || !Set.of("PLATFORM","GLOBAL","TENANTS").contains(check.scopeKind())) throw new IllegalArgumentException();
        Instant end=com.ingot.framework.file.FileActor.until();
        return check.actions().stream().map(action->decide(check,action,normal,direct))
                .map(r->r.until().isBefore(end)?r:new Result(r.action(),r.allowed(),r.explicit(),r.scope(),end)).toList();
    }

    /** 匿名请求仅核对既有平台自有引用的创建人。普通范围与显式固定角色分配必须同时有效。 */
    @Transactional(readOnly=true)
    public Authority shareAuthority(com.ingot.cloud.iam.domain.identity.ActiveIdentity identity) {
        var actor=identity.context();
        if (actor.domain()!=AuthorizationDomain.PLATFORM) return Authority.denied();
        var normal=evaluator.evaluateForExecution(actor,true);
        var direct=evaluator.explicitPlatformGrants(actor);
        var required=Map.of(FileManagement.OBJECT,List.of("read","detail","references","download"),
                FileManagement.SHARE,List.of("read","create"));
        for (var entry:required.entrySet()) {
            var request=new Check(UUID.randomUUID().toString(),entry.getKey(),entry.getValue(),"GLOBAL",null);
            for (var action:entry.getValue()) {
                var result=decide(request,action,normal,direct);
                if (!result.allowed() || !"GLOBAL".equals(result.scope().kind())) return Authority.denied();
            }
        }
        var until=normal.expiresAt().isBefore(direct.expiresAt())?normal.expiresAt():direct.expiresAt();
        var version=com.ingot.framework.file.FileBindings.hash(identity.accountVersion()+":"+identity.memberVersion()
                +":"+normal.version()+":"+direct.version());
        return new Authority(true,version,until.toString());
    }

    static Result decide(Check check,String action,AuthorizationView normal,AuthorizationView direct) {
        String code=FileManagement.code(check.resource(),action);
        var base=normal.scope(code).clauses();
        boolean high=FileManagement.EXPLICIT.contains(action);
        boolean global=base.stream().anyMatch(ScopeClause::all);
        // 仅在线确认的系统直接分配可证明这四项全域配置资格。组织范围仍由 cross-tenant 独立核验。
        boolean adminConfiguration=global && normal.platformAdministrator() && "GLOBAL".equals(check.scopeKind())
                && ADMIN_CONFIGURATION.contains(code);
        var proof=high && !adminConfiguration?direct.scope(code).clauses():base;
        boolean all=global && proof.stream().anyMatch(ScopeClause::all)
                && !"cross-tenant".equals(action);
        var ids=new HashSet<String>();
        for (var clause:proof) {
            if (clause.all() && !"cross-tenant".equals(action)) {
                for (var b:base) ids.addAll(b.objectIds());
            } else ids.addAll(clause.objectIds());
        }
        ids.removeIf(id->!id.matches("[1-9][0-9]{0,18}") || base.stream().noneMatch(b->b.all() || b.objectIds().contains(id)));
        if ("TENANTS".equals(check.scopeKind())) {
            if (check.tenantIds()==null) throw new IllegalArgumentException();
            if (all) ids.addAll(check.tenantIds());
            ids.retainAll(check.tenantIds());
            all=false;
        } else if ("PLATFORM".equals(check.scopeKind())) ids.clear();
        boolean allowed=all || !ids.isEmpty();
        Instant until=normal.expiresAt();
        if (high && direct.expiresAt().isBefore(until)) until=direct.expiresAt();
        return new Result(action,allowed,high && allowed,
                new Range(all?"GLOBAL":allowed?"TENANTS":"NONE",all?null:ids),until);
    }
}
