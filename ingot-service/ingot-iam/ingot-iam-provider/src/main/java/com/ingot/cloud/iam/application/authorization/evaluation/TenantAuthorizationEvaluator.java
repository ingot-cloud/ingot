package com.ingot.cloud.iam.application.authorization.evaluation;

import com.ingot.cloud.iam.application.authorization.read.IamReadRequestContext;
import com.ingot.cloud.iam.domain.authorization.ResolvedActionScope;
import com.ingot.cloud.iam.domain.authorization.ScopeBinder;
import com.ingot.cloud.iam.domain.authorization.ScopeClause;
import com.ingot.cloud.iam.infrastructure.persistence.EntitlementRepository;
import com.ingot.cloud.iam.infrastructure.persistence.DepartmentClosure;
import com.ingot.framework.commons.model.iam.ActionScopeCeiling;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.IamAction;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.commons.model.iam.ScopeBinding;
import com.ingot.framework.commons.model.iam.ScopeExpression;

import com.ingot.cloud.iam.domain.authorization.RoleFieldSource;

import com.ingot.cloud.iam.domain.authorization.AuthorizationView;

import com.ingot.cloud.iam.application.diagnosis.model.DecisionSource;
import com.ingot.cloud.iam.domain.assignment.GrantStatus;
import com.ingot.cloud.iam.domain.assignment.TenantAssignmentOptionKind;
import com.ingot.cloud.iam.domain.tenant.TenantAuthorizationConstants;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.Duration;
import java.util.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.ingot.cloud.iam.infrastructure.persistence.TenantRoleDefinitionRepository;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.TenantAdministrationMapper;
import com.ingot.cloud.iam.infrastructure.persistence.projection.TenantAdministrationRows;
import com.ingot.cloud.iam.infrastructure.serialization.IamJsonCodec;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * <p>每次租户请求读取当前拥有者、角色头、来源委派及有效开通，失败关闭。</p>
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class TenantAuthorizationEvaluator {
    private static final Duration DISPLAY_WINDOW = Duration.ofSeconds(30);
    private static final TypeReference<Map<String, ScopeBinding>> BINDINGS = new TypeReference<>() { };
    private static final TypeReference<List<ScopeExpression>> SCOPES = new TypeReference<>() { };
    private static final List<IamAction> ASSIGNMENT_ENTRIES = List.of(IamAction.TENANT_ASSIGNMENT_READ,
            IamAction.TENANT_ASSIGNMENT_CREATE, IamAction.TENANT_ASSIGNMENT_UPDATE, IamAction.TENANT_ASSIGNMENT_DELETE);
    private static final Set<String> INDEPENDENT_MANAGEMENT = java.util.stream.Stream.concat(ASSIGNMENT_ENTRIES.stream(),java.util.stream.Stream.of(
            IamAction.TENANT_ROLE_CREATE,IamAction.TENANT_ROLE_UPDATE,IamAction.TENANT_ROLE_STATUS,IamAction.TENANT_ROLE_DELETE,IamAction.TENANT_ROLE_PREVIEW,
            IamAction.TENANT_DELEGATION_READ,IamAction.TENANT_DELEGATION_CREATE,IamAction.TENANT_DELEGATION_UPDATE,IamAction.TENANT_DELEGATION_DELETE,IamAction.TENANT_DELEGATION_PREVIEW))
            .map(IamAction::getCode).collect(java.util.stream.Collectors.toUnmodifiableSet());
    private final TenantAdministrationMapper live;
    private final TenantRoleDefinitionRepository roles;
    private final EntitlementRepository entitlements;
    private final DepartmentClosure departments;

    /** 按当前事实生成授权视图；调用方先校验凭证及改密限制。 */
    public AuthorizationView evaluate(AuthorizationContext actor) {
        return evaluate(actor, !IamReadRequestContext.tenantPermissionsOnly(actor));
    }

    /** 单次求值可省略只用于完整版本的依赖汇总，身份、授权来源和截止时间总是重读。 */
    AuthorizationView evaluate(AuthorizationContext actor, boolean includeVersion) {
        BigInteger tenant = new BigInteger(actor.tenantId()), member = new BigInteger(actor.memberId());
        var identity = live.owner(tenant, member);
        if (identity == null) throw new BizException(IamReasonCode.IDENTITY_INVALID);
        Instant deadline = Instant.now().plus(DISPLAY_WINDOW);
        Set<String> codes = new LinkedHashSet<>(), governed = new LinkedHashSet<>();
        Map<String, List<ScopeClause>> scopes = new LinkedHashMap<>();
        List<RoleFieldSource> fieldSources = new ArrayList<>();
        List<Object> fingerprint = new ArrayList<>();
        fingerprint.add(identity);
        if (includeVersion) {
            fingerprint.add(live.dependencies(tenant));
        }
        boolean owner = member.equals(identity.ownerMemberId());
        // 非拥有者的开通和期限由下方成员实际命中的授权确定。全租户应用列表只进入完整版本。
        var applications = owner || includeVersion ? live.applications(tenant) : List.<TenantAdministrationRows.Application>of();
        if (includeVersion) fingerprint.add(applications);
        if (owner) {
            var actions = live.ownerActions(tenant);
            fingerprint.add(actions);
            actions.forEach(a -> { codes.add(a.actionCode()); governed.add(a.actionCode());
                scopes.put(a.actionCode(), List.of(ScopeClause.universe())); });
            for (var app : applications) deadline = earlier(deadline, app.expiresAt());
        } else {
            var assignments = live.effectiveAssignments(tenant, member);
            var heads=assignments.isEmpty()?List.<TenantAdministrationRows.Role>of():live.roleHeads(tenant,assignments.stream().map(TenantAdministrationRows.Assignment::roleId).distinct().toList()).stream().filter(role->Boolean.TRUE.equals(role.enabled())).toList();
            var definitions=roles.definitions(heads);
            var headsById=heads.stream().collect(java.util.stream.Collectors.toMap(TenantAdministrationRows.Role::id,java.util.function.Function.identity()));
            Map<BigInteger, List<TenantAdministrationRows.Ceiling>> ceilings = new HashMap<>();
            Map<BigInteger,TenantAdministrationRows.Delegation> sourcesById=new HashMap<>();
            Map<BigInteger,List<BigInteger>> allowedRolesBySource=new HashMap<>();
            Map<ScopeClause,ScopeClause> expanded = new HashMap<>();
            Set<BigInteger> ids = new LinkedHashSet<>();
            fingerprint.add(heads);fingerprint.add(assignments);
            definitions.values().forEach(definition->definition.grants().forEach(grant->ids.add(new BigInteger(grant.actionId()))));
            Map<String, TenantAdministrationRows.Action> actions = new HashMap<>();
            if (!ids.isEmpty()) live.actions(List.copyOf(ids)).forEach(a -> actions.put(a.actionId().toString(), a));
            fingerprint.add(actions);
            var candidateApps = actions.values().stream().filter(action -> Boolean.TRUE.equals(action.enabled()))
                    .map(TenantAdministrationRows.Action::applicationId).toList();
            var matches = entitlements.memberEntitlements(tenant, member, candidateApps);
            for (var assignment : assignments) {
                var definition = definitions.get(assignment.roleId());
                if (definition == null) continue;
                TenantAdministrationRows.Delegation source=null;
                if(assignment.delegationGrantId()!=null) {
                    source=sourcesById.computeIfAbsent(assignment.delegationGrantId(),id->live.delegation(tenant,id));
                    if(source==null || source.status()!=GrantStatus.ACTIVE || !allowedRolesBySource.computeIfAbsent(source.id(),live::delegatedRoles).contains(assignment.roleId()))continue;
                    if(assignment.groupId()!=null && !live.groupWithinSource(new com.ingot.cloud.iam.infrastructure.persistence.TenantAuthorizationOptionSql.Query(tenant,source.administratorMemberId(),source.id(),TenantAssignmentOptionKind.GROUP,"%",List.of(),1,0),assignment.groupId()))continue;
                    deadline=earlier(deadline,source.validUntil());fingerprint.add(source);
                }
                var bindings = IamJsonCodec.read(assignment.scopeBindings(), BINDINGS);
                var limits = assignment.delegationGrantId() == null ? List.<TenantAdministrationRows.Ceiling>of()
                    : ceilings.computeIfAbsent(assignment.delegationGrantId(), live::ceilings);
                fingerprint.add(limits);
                for (var grant : definition.grants()) {
                    var action = actions.get(grant.actionId());
                    if (action == null || !Boolean.TRUE.equals(action.enabled()) || assignment.delegationGrantId()!=null && INDEPENDENT_MANAGEMENT.contains(action.actionCode())) continue;
                    var entitlement = matches.get(action.applicationId());
                    if (entitlement == null) continue;
                    deadline = earlier(deadline, entitlement.earliestExpiry());
                    boolean missing = grant.scopes().stream().filter(s -> s.parameterKey() != null).anyMatch(s -> {
                        var expected = definition.parameterDefinitions().stream().filter(p -> p.key().equals(s.parameterKey())).findFirst().orElse(null);
                        var binding = bindings.get(s.parameterKey());
                        return expected == null || binding == null || binding.kind() != expected.kind();
                    });
                    if (missing) continue;
                    var clauses = ScopeBinder.bind(grant, bindings);
                    if (assignment.delegationGrantId() != null) {
                        var limit = limits.stream().filter(c -> c.resourceId().equals(action.resourceId())).findFirst().orElse(null);
                        if (limit == null) continue;
                        var ceiling = new ActionScopeCeiling(grant.actionId(), IamJsonCodec.read(limit.scopes(),SCOPES), IamJsonCodec.read(limit.scopeBindings(),BINDINGS));
                        clauses = ScopeBinder.intersect(expand(tenant,clauses,expanded),expand(tenant,ScopeBinder.bind(ceiling),expanded));

                    } else governed.add(action.actionCode());
                    deadline = earlier(deadline, assignment.validUntil());
                    codes.add(action.actionCode()); scopes.computeIfAbsent(action.actionCode(), key -> new ArrayList<>()).addAll(clauses);
                    fieldSources.add(new RoleFieldSource(assignment.id(), assignment.groupId(),
                        assignment.delegationGrantId() == null ? null : assignment.delegationGrantId().longValueExact(),
                        headsById.get(assignment.roleId()).currentRevisionId().longValueExact(), action.actionCode(), clauses));
                }
            }
            var sources = live.mine(tenant, member);
            var enabled = (sources.isEmpty() ? List.<TenantAdministrationRows.Action>of() : live.ownerActions(tenant)).stream().map(TenantAdministrationRows.Action::actionCode).collect(java.util.stream.Collectors.toSet());
            for (var source : sources) {
                // 有效来源只给分配入口；完整治理集合和业务范围不增加。
                if (live.delegatedRoles(source.id()).stream().noneMatch(id -> {
                    var role = live.role(tenant, id); return role != null && Boolean.TRUE.equals(role.enabled());
                })) continue;
                ASSIGNMENT_ENTRIES.stream().map(IamAction::getCode).filter(enabled::contains).forEach(codes::add);
                deadline = earlier(deadline, source.validUntil()); fingerprint.add(source);
            }
        }
        Map<String, ResolvedActionScope> resolved = new LinkedHashMap<>();
        codes.forEach(code -> resolved.put(code, new ResolvedActionScope(scopes.getOrDefault(code, List.of()))));
        fingerprint.add(resolved);fingerprint.add(governed);
        return new AuthorizationView(List.copyOf(codes), List.copyOf(governed), resolved,
            includeVersion ? fingerprint(fingerprint) : null, deadline, fieldSources, false, owner);
    }

    /** 诊断租户来源，不把内部快照标识作为可分配版本输出。 */
    public List<DecisionSource> sources(AuthorizationContext actor, String actionId) {
        var view = evaluate(actor);
        var action = live.actions(List.of(new BigInteger(actionId))).stream().findFirst().orElse(null);
        if (action == null || !view.actionCodes().contains(action.actionCode())) return List.of();
        if (view.tenantOwner()) return List.of(new DecisionSource(null, null, null, "当前组织拥有者 / 本组织已开通应用全部权限", null, null));
        Map<BigInteger, TenantAdministrationRows.Assignment> rows = new HashMap<>();
        live.effectiveAssignments(new BigInteger(actor.tenantId()), new BigInteger(actor.memberId())).forEach(a -> rows.put(a.id(), a));
        return view.fieldSources().stream().filter(s -> s.actionCode().equals(action.actionCode()) && rows.containsKey(s.assignmentId())).map(s -> {
            var row = rows.get(s.assignmentId());
            return new DecisionSource(s.assignmentId().toString(), s.delegationId() == null ? null : s.delegationId().toString(),
                null, row.roleName(), null, row.roleId().toString());
        }).toList();
    }

    private List<ScopeClause> expand(BigInteger tenant,List<ScopeClause> clauses,Map<ScopeClause,ScopeClause> compiled) {
        return clauses.stream().map(clause->compiled.computeIfAbsent(clause,key->{
            if(key.departmentIds().isEmpty())return key;
            var ids=departments.expand(tenant,key.departmentIds().stream().map(BigInteger::new).toList(),key.departmentDescendants());
            if(ids.isEmpty())return new ScopeClause(false,false,false,false,List.of(),false,List.of());
            return new ScopeClause(key.all(),key.self(),key.memberDepartments(),key.memberDepartmentDescendants(),ids.stream().map(BigInteger::toString).toList(),false,key.objectIds());
        })).toList();
    }

    private static String fingerprint(List<Object> parts) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance(TenantAuthorizationConstants.FINGERPRINT_ALGORITHM)
                .digest(parts.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch(java.security.NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }

    private static Instant earlier(Instant deadline, LocalDateTime boundary) {
        if (boundary == null) return deadline;
        Instant end = boundary.toInstant(ZoneOffset.UTC); return end.isBefore(deadline) ? end : deadline;
    }
}
