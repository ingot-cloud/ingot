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
    private final CurrentIdentityService current;
    private final AuthorizationEvaluator evaluator;

    /** 仅使用在线恢复的成员，SYSTEM 的动态 ALL 只可用于普通准入。 */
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

    static Result decide(Check check,String action,AuthorizationView normal,AuthorizationView direct) {
        String code=FileManagement.code(check.resource(),action);
        var base=normal.scope(code).clauses();
        boolean high=FileManagement.EXPLICIT.contains(action);
        var proof=high?direct.scope(code).clauses():base;
        boolean all=base.stream().anyMatch(ScopeClause::all) && proof.stream().anyMatch(ScopeClause::all)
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
