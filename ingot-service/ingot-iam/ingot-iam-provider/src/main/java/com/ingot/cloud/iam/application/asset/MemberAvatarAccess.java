package com.ingot.cloud.iam.application.asset;

import java.math.BigInteger;
import java.util.*;
import com.ingot.cloud.iam.application.authorization.IamAccess;
import com.ingot.cloud.iam.application.authorization.evaluation.ResourceScopeAccessService;
import com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders;
import com.ingot.cloud.iam.application.authorization.extension.RoleFieldPermissionService;
import com.ingot.cloud.iam.application.policy.FieldAccessEvaluator;
import com.ingot.cloud.iam.domain.policy.MemberFieldKey;
import com.ingot.framework.authorization.FieldPolicyProcessor;
import com.ingot.framework.commons.model.iam.*;
import com.ingot.framework.commons.model.iam.extension.ScopeCondition;
import com.ingot.framework.commons.model.iam.extension.ScopeTarget;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * <p>成员资料和应用可用人群共享同一批对象与头像字段判定。本人资料的额外权限只在文件读取入口使用。</p>
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class MemberAvatarAccess {
    private final IamAccess access;
    private final ResourceScopeAccessService scopes;
    private final RoleFieldPermissionService platformFields;
    private final FieldAccessEvaluator fields;

    public Set<BigInteger> visible(AuthorizationContext identity,List<BigInteger> ids) {
        if (ids.isEmpty()) return Set.of();
        boolean platform=identity.domain()==AuthorizationDomain.PLATFORM;
        var action=platform?IamAction.PLATFORM_MEMBER_READ:IamAction.TENANT_MEMBER_READ;
        var candidates=new HashSet<BigInteger>();
        if (access.allows(identity.domain(),action,false)) {
            var visible=scopes.visibleMembers(identity,scopes.memberReadForExecution(identity,action),ids);
            if (platform) {
                var policy=platformFields.fresh(BuiltinResourceProviders.PLATFORM_MEMBER_RESOURCE,identity,action);
                for (var id:visible) {
                    var target=new ScopeTarget(id.toString(),id.toString(),null,List.of());
                    if (full(FieldPolicyProcessor.access(policy,target))) candidates.add(id);
                }
            } else {
                var snapshot=fields.tenantAvatar(Long.parseLong(identity.tenantId()));
                var batch=fields.prepare(snapshot,Long.parseLong(identity.memberId()),
                        visible.stream().map(BigInteger::longValueExact).toList());
                // 当前批次内没有目标规则时，头像可见性仅依赖本次查看者的字段快照。
                if (!visible.isEmpty() && batch.rules().isEmpty()) {
                    if (full(fields.memberAccess(batch,visible.iterator().next().longValueExact()))) candidates.addAll(visible);
                } else {
                    for (var id:visible) if (full(fields.memberAccess(batch,id.longValueExact()))) candidates.add(id);
                }
            }
        }
        candidates.retainAll(new HashSet<>(ids));
        return candidates;
    }

    /** 目录无法表达逐人成员字段规则，只有全范围且字段统一可见时开放。 */
    boolean directory(AuthorizationContext identity) {
        return directory(identity,false);
    }

    boolean directory(AuthorizationContext identity,boolean write) {
        if (identity.domain()!=AuthorizationDomain.PLATFORM) return false;
        var action=write?IamAction.PLATFORM_MEMBER_UPDATE:IamAction.PLATFORM_MEMBER_READ;
        if (!access.allows(identity.domain(),action,false) ||
                !scopes.memberReadForExecution(identity,action).coversAll()) return false;
        var policy=platformFields.fresh(BuiltinResourceProviders.PLATFORM_MEMBER_RESOURCE,identity,action);
        var avatar=MemberFieldKey.VALUE_AVATAR;
        // 平台字段按授权并集合并。用同一条全域头像授权证明资格，不能拿本人或个别成员的结果代表全体。
        if (policy.mergeMode()!=FieldMergeMode.GRANTS || !policy.defaults().containsKey(avatar)
                || !permits(policy.ceilings().get(avatar),write)) return false;
        return policy.rules().stream().anyMatch(rule->avatar.equals(rule.fieldKey())
                && permits(rule.access(),write) && rule.scope().stream().anyMatch(ScopeCondition::all));
    }

    private static boolean full(Map<String,FieldAccess> values) {
        return permits(values.get(MemberFieldKey.VALUE_AVATAR),false);
    }

    private static boolean permits(FieldAccess field,boolean write) {
        return field!=null && field.visibility()==FieldVisibility.FULL && (!write || field.editable());
    }
}
