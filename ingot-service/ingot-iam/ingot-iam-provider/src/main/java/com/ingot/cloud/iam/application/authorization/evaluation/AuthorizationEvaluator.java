package com.ingot.cloud.iam.application.authorization.evaluation;

import com.ingot.cloud.iam.domain.authorization.AuthorizationCacheNames;
import com.ingot.cloud.iam.domain.authorization.ResolvedActionScope;
import com.ingot.cloud.iam.domain.authorization.ScopeBinder;
import com.ingot.cloud.iam.domain.authorization.ScopeClause;
import com.ingot.cloud.iam.infrastructure.persistence.AuthorizationEvaluationRepository;

import com.ingot.cloud.iam.domain.authorization.RoleFieldSource;

import com.ingot.cloud.iam.domain.authorization.AuthorizationView;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import com.fasterxml.jackson.core.type.TypeReference;
import com.ingot.cloud.iam.application.authorization.IamActionAuthorizer;
import com.ingot.cloud.iam.application.authorization.read.IamReadRequestContext;
import com.ingot.cloud.iam.infrastructure.persistence.projection.AuthorizationEvalRows;
import com.ingot.cloud.iam.domain.role.RoleRevisionSnapshot;
import com.ingot.cloud.iam.domain.role.RoleSynthesis;
import com.ingot.cloud.iam.infrastructure.cache.RoleSynthesisCache;
import com.ingot.cloud.iam.infrastructure.serialization.IamJsonCodec;
import com.ingot.framework.cache.spi.LayeredCache;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.ActionGrant;
import com.ingot.framework.commons.model.iam.ActionScopeCeiling;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.iam.IamAction;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.cloud.iam.domain.role.RoleDelta;
import com.ingot.framework.commons.model.iam.ScopeBinding;
import com.ingot.framework.commons.model.iam.ScopeExpression;
import org.apache.ibatis.exceptions.PersistenceException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/**
 * <p>按身份、开通、人群、组展开和角色合成求值精确 ACTION，失败关闭且不使用过期放行。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Primary
@Service
public class AuthorizationEvaluator implements IamActionAuthorizer {
    private static final TypeReference<List<ScopeExpression>> SCOPES = new TypeReference<>() {
    };
    private static final TypeReference<Map<String, ScopeBinding>> BINDINGS = new TypeReference<>() {
    };
    private static final String KEY_SEPARATOR = ":";
    private static final String PLATFORM_TENANT = "0";
    /**
     * 授权视图最长热窗口，与模块授权缓存的 TTL 上限一致。
     */
    private static final Duration MAX_HOT_WINDOW = Duration.ofSeconds(30);
    private final AuthorizationEvaluationRepository evaluations;
    private final TenantAuthorizationEvaluator tenantEvaluator;
    private final ObjectProvider<LayeredCache<String, AuthorizationView>> cache;
    private final ObjectProvider<RoleSynthesisCache> synthesis;

    /**
     * 绑定求值查询、授权热缓存与角色合成派生缓存。
     * <p>保留显式构造器，因为 Lombok 不会复制参数上的 {@link Qualifier}。</p>
     *
     * @param evaluations 授权求值查询
     * @param cache 授权视图缓存；测试可空
     * @param synthesis 角色合成派生缓存；测试可空
     * @param tenantEvaluator 租户当前授权求值器
     */
    public AuthorizationEvaluator(AuthorizationEvaluationRepository evaluations,
                                  @Qualifier(AuthorizationCacheNames.VIEW_CACHE_BEAN)
                                  ObjectProvider<LayeredCache<String, AuthorizationView>> cache,
                                  ObjectProvider<RoleSynthesisCache> synthesis, TenantAuthorizationEvaluator tenantEvaluator) {
        this.evaluations = evaluations;
        this.tenantEvaluator = tenantEvaluator;
        this.cache = cache;
        this.synthesis = synthesis;
    }

    /**
     * 读取账号改密状态，不接受授权热缓存或管理员资格替代；显式只读请求内共享本次查询。
     * @param actor 可信成员身份
     * @return 是否必须改密
     */
    public boolean passwordChangeRequired(AuthorizationContext actor) {
        if (actor == null) throw new BizException(IamReasonCode.IDENTITY_INVALID);
        return IamReadRequestContext.passwordRequired(actor, () -> passwordChangeRequiredRaw(actor));
    }

    private boolean passwordChangeRequiredRaw(AuthorizationContext actor) {
        try {
            return evaluations.passwordChangeRequired(actor);
        } catch (DataAccessException | PersistenceException failure) {
            throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private AuthorizationView passwordRestrictedView() {
        return new AuthorizationView(List.of(), List.of(), Map.of(),
                IamReasonCode.PASSWORD_CHANGE_REQUIRED.getCode(), Instant.now().plus(MAX_HOT_WINDOW), List.of(), false);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Admission admit(AuthorizationContext actor, IamAction action) {
        return new Admission(authorized(actor, action).governedCodes().contains(action.getCode()));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Map<IamAction, Admission> capabilities(AuthorizationContext actor, Collection<IamAction> actions) {
        if (actor == null) {
            throw new BizException(IamReasonCode.IDENTITY_INVALID);
        }
        if (actions.isEmpty()) {
            return Map.of();
        }
        // 展示资格使用实时来源，仅在已声明的同一次只读请求内复用，写命令始终重验。
        AuthorizationView view = evaluateFresh(actor);
        Set<String> allowed = new LinkedHashSet<>(view.actionCodes());
        Set<String> governed = new LinkedHashSet<>(view.governedCodes());
        Map<IamAction, Admission> result = new LinkedHashMap<>();
        for (IamAction action : actions) {
            if (allowed.contains(action.getCode())) {
                result.put(action, new Admission(governed.contains(action.getCode())));
            }
        }
        return Map.copyOf(result);
    }

    /**
     * 读取指定操作的已求值范围；无操作时拒绝，有操作但无对象时返回空范围。
     *
     * @param actor 已验证身份
     * @param action 精确 ACTION
     * @return 范围并集
     */
    public ResolvedActionScope scope(AuthorizationContext actor, IamAction action) {
        return authorized(actor, action).scope(action.getCode());
    }

    /**
     * 校验授权并返回本次判定所用的同一份快照，避免准入与范围来自不同版本。
     */
    private AuthorizationView authorized(AuthorizationContext actor, IamAction action) {
        if (actor == null || action == null) {
            throw new BizException(IamReasonCode.IDENTITY_INVALID);
        }
        try {
            if (passwordChangeRequired(actor)) throw new BizException(IamReasonCode.PASSWORD_CHANGE_REQUIRED);
            // 本次准入刚校验过改密限制，直接按最新事实求值。独立的回显检查仍自行校验。
            AuthorizationView view = actor.domain() == AuthorizationDomain.TENANT && action == IamAction.TENANT_MEMBER_UPDATE
                    ? tenantEvaluator.evaluate(actor, false) : evaluateForExecution(actor, action.getOperation().isMutating());
            if (!view.actionCodes().contains(action.getCode())) {
                throw new BizException(IamReasonCode.ACTION_DENIED);
            }
            return view;
        } catch (BizException exception) {
            throw exception;
        } catch (DataAccessException | PersistenceException exception) {
            var failure = new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
            failure.initCause(exception);
            throw failure;
        }
    }

    /**
     * 计算当前身份的有效精确操作集合，优先命中分层缓存。
     *
     * @param actor 已验证身份
     * @return 操作码、范围与版本
     */
    public AuthorizationView evaluateForExecution(AuthorizationContext actor, boolean mutating) {
        return mutating || actor.domain() == AuthorizationDomain.TENANT ? evaluateFresh(actor) : evaluate(actor);
    }

    /** 读取未过期授权视图。 @param actor 可信身份 @return 授权视图 */
    public AuthorizationView evaluate(AuthorizationContext actor) {
        if (actor != null && (actor.domain() == AuthorizationDomain.TENANT || IamReadRequestContext.fileReadActive(actor))) return evaluateFresh(actor);
        return IamReadRequestContext.view(actor, false, () -> evaluateCached(actor));
    }

    private AuthorizationView evaluateCached(AuthorizationContext actor) {
        if (actor == null) {
            throw new BizException(IamReasonCode.IDENTITY_INVALID);
        }
        if (passwordChangeRequired(actor)) return passwordRestrictedView();
        LayeredCache<String, AuthorizationView> layered = cache == null ? null : cache.getIfAvailable();
        String key = cacheKey(actor);
        if (layered == null) {
            return evaluateRaw(key);
        }
        AuthorizationView view = layered.get(key);
        if (view != null && !view.expired(Instant.now())) {
            return view;
        }
        // 命中已过期快照时清掉各层再重载，L2 回填 L1 不得为过期视图续命。
        layered.evict(key);
        return layered.get(key);
    }

    /**
     * 按缓存键从数据库求值，不读热缓存。
     *
     * @param cacheKey {@link #cacheKey(AuthorizationContext)} 生成的键
     * @return 操作码与版本
     */
    public AuthorizationView evaluateRaw(String cacheKey) {
        return evaluateRaw(contextFromKey(cacheKey), false);
    }

    /**
     * 生成授权视图缓存键。
     *
     * @param actor 已验证身份
     * @return 域、租户与成员组成的键
     */
    public static String cacheKey(AuthorizationContext actor) {
        String tenant = actor.tenantId() == null || actor.tenantId().isBlank() ? PLATFORM_TENANT : actor.tenantId();
        return actor.domain().name() + KEY_SEPARATOR + tenant + KEY_SEPARATOR + actor.memberId();
    }

    /** {@inheritDoc} */
    @Override
    public boolean platformAdministrator(AuthorizationContext actor) {
        if (actor == null || actor.domain() != AuthorizationDomain.PLATFORM) return false;
        try {
            if (passwordChangeRequired(actor)) return false;
            return !evaluations.platformAdministrators(actor.memberId()).isEmpty();
        } catch (BizException failure) {
            if (IamReasonCode.IDENTITY_INVALID.getCode().equals(failure.getCode())) return false;
            throw failure;
        } catch (DataAccessException | PersistenceException failure) {
            throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private AuthorizationView administratorView(AuthorizationContext actor,
            List<AuthorizationEvalRows.Assignment> assignments) {
        var actions = evaluations.enabledPlatformActions();
        var codes = actions.stream().map(AuthorizationEvalRows.IndexedAction::code).distinct().toList();
        Map<String, ResolvedActionScope> scopes = new LinkedHashMap<>();
        codes.forEach(code -> scopes.put(code, new ResolvedActionScope(List.of(ScopeClause.universe()))));
        Deadline deadline = new Deadline();
        assignments.forEach(row -> deadline.merge(row.validUntil()));
        // 平台启用目录按操作 ID 排序。直接散列投影会包含枚举的 JVM 对象标识，导致跨副本复核误判变更。
        int catalogVersion = 1;
        for (var action : actions) {
            catalogVersion = 31 * catalogVersion + Objects.hash(action.id(), action.applicationId(), action.code());
        }
        String version = "administrator" + KEY_SEPARATOR + assignments.stream()
                .map(row -> row.assignmentId() + KEY_SEPARATOR + row.revisionId()).collect(java.util.stream.Collectors.joining(KEY_SEPARATOR))
                + KEY_SEPARATOR + Integer.toUnsignedString(catalogVersion);
        return new AuthorizationView(codes, codes, scopes, version, deadline.expiresAt(Instant.now()), List.of(), true);
    }

    /** 成员修改准入及回显只消费权限。每次独立求值，不向读请求或共享缓存写入不含版本的视图。 */
    public AuthorizationView tenantMemberPermissions(AuthorizationContext actor) {
        if (actor.domain() != AuthorizationDomain.TENANT) throw new BizException(IamReasonCode.IDENTITY_INVALID);
        if (passwordChangeRequired(actor)) return passwordRestrictedView();
        try {
            return tenantEvaluator.evaluate(actor, false);
        } catch (DataAccessException | PersistenceException exception) {
            var failure = new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
            failure.initCause(exception);
            throw failure;
        }
    }

    private AuthorizationView evaluateFresh(AuthorizationContext actor) {
        return IamReadRequestContext.view(actor, true, () -> evaluateRaw(actor, true));
    }

    /**
     * 实时读取平台成员的有效普通直接分配。调用方仍须与正常操作授权和请求范围取交集。
     * 系统角色、组展开与委派均不得提供显式资格。
     * @param actor 已验证的平台身份
     * @return 仅来自有效直接分配的操作与范围
     */
    public AuthorizationView explicitPlatformGrants(AuthorizationContext actor) {
        if (actor.domain() != AuthorizationDomain.PLATFORM) throw new IllegalArgumentException("仅限平台身份");
        return evaluateRaw(actor, false, true);
    }

    private AuthorizationView evaluateRaw(AuthorizationContext actor, boolean requestPassword) {
        return evaluateRaw(actor, requestPassword, false);
    }

    private AuthorizationView evaluateRaw(AuthorizationContext actor, boolean requestPassword, boolean explicit) {
        try {
            if (requestPassword ? passwordChangeRequired(actor) : passwordChangeRequiredRaw(actor)) return passwordRestrictedView();
            if (actor.domain() == AuthorizationDomain.TENANT) return tenantEvaluator.evaluate(actor);
            if (!explicit && actor.domain() == AuthorizationDomain.PLATFORM) {
                var administrators = evaluations.platformAdministrators(actor.memberId());
                if (!administrators.isEmpty()) return administratorView(actor, administrators);
            }
            List<AssignmentEval> assignments = new ArrayList<>();
            if (explicit) {
                var self = evaluations.selfAssigned(actor);
                assignments.addAll(mapAssignments(actor, evaluations.listDirectAssignments(actor).stream()
                        .filter(row -> row.groupId() == null && row.delegationGrantId() == null && row.assignmentId() != null
                                && row.assignmentVersion() != null && !self.contains(row.assignmentId())
                                && (row.revisionKind() == com.ingot.framework.commons.model.iam.RoleKind.PLATFORM_CUSTOM
                                || row.revisionKind() == com.ingot.framework.commons.model.iam.RoleKind.SHARED))
                        .toList()));
            } else {
                assignments.addAll(directAssignments(actor));
                assignments.addAll(groupAssignments(actor));
            }
            Set<String> codes = new LinkedHashSet<>();
            Set<String> governed = new LinkedHashSet<>();
            Map<String, List<ScopeClause>> scopes = new LinkedHashMap<>();
            Set<String> sources = explicit ? new TreeSet<>() : new LinkedHashSet<>();
            List<RoleFieldSource> fieldSources = new ArrayList<>();
            EvaluationScope scope = new EvaluationScope();
            Deadline deadline = scope.deadline;
            Map<Long, List<ActionGrant>> revisionGrants = new HashMap<>();
            Set<BigInteger> actionIds = new LinkedHashSet<>();
            for (AssignmentEval assignment : assignments) {
                List<ActionGrant> grants = revisionGrants.computeIfAbsent(assignment.revisionId(), this::synthesized);
                grants.forEach(grant -> actionIds.add(new BigInteger(grant.actionId())));
            }
            for (AuthorizationEvalRows.IndexedAction action : evaluations.listActionsByIds(actionIds)) {
                scope.actions.put(action.id(), action);
            }
            Map<Long, Map<String, ActionScopeCeiling>> delegationCeilings = new HashMap<>();
            for (AssignmentEval assignment : assignments) {
                List<ActionGrant> grants = revisionGrants.get(assignment.revisionId());
                // 文件分享复核要识别撤销后重授同一角色版本，且不能受查询返回顺序影响。
                sources.add(explicit
                        ? "grant/" + assignment.assignmentId() + "/" + assignment.assignmentVersion() + "/" + assignment.revisionId()
                        : Long.toString(assignment.revisionId()));
                Map<String, ActionScopeCeiling> ceilings = assignment.delegationId() == null
                        ? Map.of() : delegationCeilings.computeIfAbsent(assignment.delegationId(), this::ceilings);
                boolean delegated = assignment.delegationId() != null;
                for (ActionGrant grant : grants) {
                    String code = actionCode(actor, new BigInteger(grant.actionId()), scope);
                    if (code == null) {
                        continue;
                    }
                    // 只有真正贡献了操作的分配才收紧热窗口。
                    deadline.merge(assignment.validUntil());
                    deadline.merge(assignment.delegationValidUntil());
                    ActionScopeCeiling ceiling = delegated ? ceilings.get(grant.actionId()) : null;
                    if (delegated && ceiling == null) {
                        continue;
                    }
                    List<ScopeClause> clauses = ScopeBinder.constrain(
                            ScopeBinder.bind(grant, assignment.bindings()), ceiling);
                    var contributed = clauses.stream().filter(clause -> !clause.empty()).toList();
                    fieldSources.add(new RoleFieldSource(assignment.assignmentId(), assignment.groupId(),
                            assignment.delegationId(), assignment.revisionId(), code, contributed));
                    codes.add(code);
                    if (!delegated) {
                        // 非委派来源即完整治理资格，受限方只能凭自己的委派派生授权。
                        governed.add(code);
                    }
                    scopes.computeIfAbsent(code, key -> new ArrayList<>()).addAll(clauses.stream()
                            .filter(clause -> !clause.empty()).toList());
                }
            }
            // 委派仅补充分配入口，绝不向业务范围或完整治理资格集合写入。
            var effectiveDelegations = evaluations.effectiveDelegations(actor);
            if (!effectiveDelegations.isEmpty()) {
                codes.addAll(evaluations.enabledPlatformEntries(List.of(IamAction.PLATFORM_ASSIGNMENT_READ.getCode(),
                        IamAction.PLATFORM_ASSIGNMENT_CREATE.getCode(), IamAction.PLATFORM_ASSIGNMENT_UPDATE.getCode(),
                        IamAction.PLATFORM_ASSIGNMENT_DELETE.getCode(), IamAction.PLATFORM_ASSIGNMENT_UPGRADE.getCode())));
            }
            for (var delegation : effectiveDelegations) {
                sources.add("delegation" + KEY_SEPARATOR + delegation.getId() + KEY_SEPARATOR + delegation.getVersion());
                deadline.merge(delegation.getValidUntil());
            }
            Map<String, ResolvedActionScope> resolved = new LinkedHashMap<>();
            for (String code : codes) {
                resolved.put(code, new ResolvedActionScope(scopes.getOrDefault(code, List.of())));
            }
            String version = sources.isEmpty() ? "0" : String.join(KEY_SEPARATOR, sources);
            return new AuthorizationView(List.copyOf(codes), List.copyOf(governed), Map.copyOf(resolved), version,
                    deadline.expiresAt(Instant.now()), fieldSources);
        } catch (DataAccessException | PersistenceException exception) {
            var failure = new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
            failure.initCause(exception);
            throw failure;
        }
    }

    /**
     * 展开真实有效分配来源及该操作范围，不伪造来源记录。
     * @param actor 被诊断的可信域成员
     * @param actionId 已验证操作
     * @return 操作对应的真实来源，披露边界由诊断入口再次过滤
     */
    public List<com.ingot.cloud.iam.application.diagnosis.model.DecisionSource> decisionSources(AuthorizationContext actor,
                                                                                    String actionId) {
        if (actor.domain() == AuthorizationDomain.TENANT) return tenantEvaluator.sources(actor, actionId);
        if (actor.domain() == AuthorizationDomain.PLATFORM) {
            var administrators = evaluations.platformAdministrators(actor.memberId());
            if (!administrators.isEmpty() && evaluations.enabledPlatformActions().stream()
                    .anyMatch(action -> action.id().toString().equals(actionId))) {
                return administrators.stream().map(row -> new com.ingot.cloud.iam.application.diagnosis.model.DecisionSource(
                        row.assignmentId().toString(), null,
                        new com.ingot.framework.commons.model.iam.RoleRevisionRef(com.ingot.framework.commons.model.iam.RoleKind.SYSTEM,
                                row.revisionId().toString()),
                        "系统超级管理员 / 分配 " + row.assignmentId() + " / 全部对象 / 注册业务字段完整可见", null)).toList();
            }
        }
        List<AuthorizationEvalRows.Assignment> rows = new ArrayList<>(evaluations.listDirectAssignments(actor));
        rows.addAll(evaluations.listGroupAssignments(actor));
        rows.removeIf(row -> invalidPlatformSystemSource(actor, row));
        var fieldVersions = actor.domain() == AuthorizationDomain.PLATFORM
                ? evaluations.fieldVersions(rows.stream().map(AuthorizationEvalRows.Assignment::revisionId).distinct().toList())
                        .stream().collect(java.util.stream.Collectors.toMap(
                                com.ingot.cloud.iam.infrastructure.persistence.entity.IamRoleRevisionEntity::getId, v -> v))
                : Map.<BigInteger, com.ingot.cloud.iam.infrastructure.persistence.entity.IamRoleRevisionEntity>of();
        List<com.ingot.cloud.iam.application.diagnosis.model.DecisionSource> result = new ArrayList<>();
        for (var row : rows) {
            for (ActionGrant grant : synthesized(row.revisionId().longValueExact())) {
                if (!grant.actionId().equals(actionId) || row.assignmentId() == null) { continue; }
                var ceiling = row.delegationGrantId() == null ? null
                        : ceilings(row.delegationGrantId().longValueExact()).get(actionId);
                if (row.delegationGrantId() != null && ceiling == null) { continue; }
                var bound = ScopeBinder.constrain(ScopeBinder.bind(grant, bindings(row.scopeBindings())), ceiling);
                String ranges = bound.isEmpty() ? "无对象范围" : bound.stream().map(clause -> clause.all() ? "全部"
                        : clause.self() ? "本人" : !clause.objectIds().isEmpty() ? "指定对象 " + clause.objectIds().size() + " 个"
                        : "部门范围").distinct().collect(java.util.stream.Collectors.joining("、"));
                String summary = "分配 " + row.assignmentId() + (row.groupId() == null ? "（直接成员）" : "（用户组 " + row.groupId() + "）")
                        + " / 固定版本 " + row.revisionId() + (row.delegationGrantId() == null ? " / 直接授权" : " / 来源委派 " + row.delegationGrantId())
                        + " / " + ranges;
                result.add(new com.ingot.cloud.iam.application.diagnosis.model.DecisionSource(row.assignmentId().toString(),
                        row.delegationGrantId() == null ? null : row.delegationGrantId().toString(),
                        row.revisionKind() == null ? null : new com.ingot.framework.commons.model.iam.RoleRevisionRef(
                                row.revisionKind(), row.revisionId().toString()), summary,
                        fieldVersions.containsKey(row.revisionId()) ? com.ingot.cloud.iam.application.authorization.extension.RoleFieldPermissionService
                                .snapshot(fieldVersions.get(row.revisionId()).getResourceFieldPermissions()) : null));
            }
        }
        return List.copyOf(result);
    }

    private static AuthorizationContext contextFromKey(String cacheKey) {
        String[] parts = cacheKey.split(KEY_SEPARATOR, 3);
        if (parts.length != 3) {
            throw new BizException(IamReasonCode.IDENTITY_INVALID);
        }
        AuthorizationDomain domain = AuthorizationDomain.valueOf(parts[0]);
        String tenantId = PLATFORM_TENANT.equals(parts[1]) ? null : parts[1];
        return new AuthorizationContext(domain, tenantId, "0", parts[2]);
    }

    private List<AssignmentEval> directAssignments(AuthorizationContext actor) {
        return mapAssignments(actor, evaluations.listDirectAssignments(actor));
    }

    private List<AssignmentEval> groupAssignments(AuthorizationContext actor) {
        return mapAssignments(actor, evaluations.listGroupAssignments(actor));
    }

    private List<AssignmentEval> mapAssignments(AuthorizationContext actor, List<AuthorizationEvalRows.Assignment> rows) {
        List<AssignmentEval> result = new ArrayList<>(rows.size());
        for (AuthorizationEvalRows.Assignment row : rows) {
            // 平台SYSTEM仅由前面的可信直接超管分支贡献权限，不作为普通组或委派角色降级生效。
            if (invalidPlatformSystemSource(actor, row)) continue;
            result.add(new AssignmentEval(row.assignmentId(), row.assignmentVersion(), row.groupId(),
                    row.revisionId().longValueExact(), bindings(row.scopeBindings()),
                    row.delegationGrantId() == null ? null : row.delegationGrantId().longValueExact(),
                    row.validUntil(), row.delegationValidUntil()));
        }
        return result;
    }

    private static boolean invalidPlatformSystemSource(AuthorizationContext actor, AuthorizationEvalRows.Assignment row) {
        return actor.domain() == AuthorizationDomain.PLATFORM
                && row.revisionKind() == com.ingot.framework.commons.model.iam.RoleKind.SYSTEM;
    }

    private Map<String, ScopeBinding> bindings(String json) {
        Map<String, ScopeBinding> bindings = IamJsonCodec.read(json, BINDINGS);
        return bindings == null ? Map.of() : bindings;
    }

    private Map<String, ActionScopeCeiling> ceilings(long delegationId) {
        Map<String, ActionScopeCeiling> ceilings = new LinkedHashMap<>();
        for (AuthorizationEvalRows.Ceiling row : evaluations.listCeilings(BigInteger.valueOf(delegationId))) {
            String actionId = row.actionId().toString();
            List<ScopeExpression> scopes = IamJsonCodec.read(row.scopes(), SCOPES);
            ceilings.put(actionId, new ActionScopeCeiling(actionId, scopes == null ? List.of() : scopes,
                    bindings(row.scopeBindings())));
        }
        return ceilings;
    }

    private List<ActionGrant> synthesized(long revisionId) {
        RoleRevisionSnapshot snapshot = snapshot(revisionId);
        if (snapshot == null) {
            return List.of();
        }
        RoleSynthesisCache derived = synthesis == null ? null : synthesis.getIfAvailable();
        if (derived != null) {
            return derived.grants(snapshot);
        }
        return RoleSynthesis.synthesize(snapshot.baseGrants(), snapshot.deltas()).grants();
    }

    private RoleRevisionSnapshot snapshot(long revisionId) {
        List<AuthorizationEvalRows.Revision> rows = evaluations.listEnabledRevisions(BigInteger.valueOf(revisionId));
        if (rows.size() != 1) {
            return null;
        }
        AuthorizationEvalRows.Revision revision = rows.getFirst();
        if (revision.baseRevisionId() == null) {
            return new RoleRevisionSnapshot(revision.id().longValueExact(), null,
                    grants(revision.id()), List.of());
        }
        return new RoleRevisionSnapshot(revision.id().longValueExact(), revision.baseRevisionId().longValueExact(),
                grants(revision.baseRevisionId()), deltas(revision.id()));
    }

    private List<ActionGrant> grants(BigInteger revisionId) {
        List<ActionGrant> result = new ArrayList<>();
        for (AuthorizationEvalRows.Grant row : evaluations.listGrants(revisionId)) {
            List<ScopeExpression> scopes = IamJsonCodec.read(row.scopes(), SCOPES);
            result.add(new ActionGrant(row.actionId().toString(), scopes == null ? List.of() : scopes));
        }
        return result;
    }

    private List<RoleDelta> deltas(BigInteger revisionId) {
        List<RoleDelta> result = new ArrayList<>();
        for (AuthorizationEvalRows.Delta row : evaluations.listDeltas(revisionId)) {
            result.add(new RoleDelta(row.actionId().toString(), row.operation(),
                    IamJsonCodec.read(row.scopes(), SCOPES)));
        }
        return result;
    }

    private String actionCode(AuthorizationContext actor, BigInteger actionId, EvaluationScope scope) {
        AuthorizationEvalRows.IndexedAction action = scope.actions.get(actionId);
        if (action == null) {
            return null;
        }
        if (!Boolean.TRUE.equals(action.enabled()) || !Boolean.TRUE.equals(action.appEnabled())) {
            return null;
        }
        if (actor.domain() == AuthorizationDomain.TENANT && action.domain() == AuthorizationDomain.TENANT) {
            AuthorizationEvalRows.Entitlement entitlement = scope.entitlements.computeIfAbsent(
                    action.applicationId(), applicationId -> evaluations.entitlement(
                            new BigInteger(actor.tenantId()), applicationId, new BigInteger(actor.memberId())));
            if (entitlement.hits() <= 0) {
                return null;
            }
            scope.deadline.merge(entitlement.earliestExpiry());
        }
        return action.code();
    }

    private record AssignmentEval(BigInteger assignmentId, BigInteger assignmentVersion, BigInteger groupId,
                                  long revisionId, Map<String, ScopeBinding> bindings, Long delegationId,
                                  LocalDateTime validUntil, LocalDateTime delegationValidUntil) {
    }

    /**
     * 单次求值内共享的期限与查询结果。同一操作或应用在多条分配上重复出现时只查一次，
     * 组与人群的部门展开代价不随授权条数放大。
     */
    private static final class EvaluationScope {
        private final Deadline deadline = new Deadline();
        private final Map<BigInteger, AuthorizationEvalRows.IndexedAction> actions = new HashMap<>();
        private final Map<BigInteger, AuthorizationEvalRows.Entitlement> entitlements = new HashMap<>();
    }

    /**
     * 收敛一次求值涉及的最近有效期边界。数据库会话为 UTC，边界按 UTC 解释。
     */
    private static final class Deadline {
        private Instant earliest;

        private void merge(LocalDateTime boundary) {
            if (boundary == null) {
                return;
            }
            Instant candidate = boundary.toInstant(ZoneOffset.UTC);
            if (earliest == null || candidate.isBefore(earliest)) {
                earliest = candidate;
            }
        }

        private Instant expiresAt(Instant now) {
            Instant window = now.plus(MAX_HOT_WINDOW);
            return earliest == null || window.isBefore(earliest) ? window : earliest;
        }
    }
}
