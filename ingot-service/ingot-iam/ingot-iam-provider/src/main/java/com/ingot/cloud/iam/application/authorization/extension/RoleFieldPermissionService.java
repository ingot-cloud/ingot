package com.ingot.cloud.iam.application.authorization.extension;

import com.ingot.cloud.iam.infrastructure.persistence.AuthorizationScopeTransportCompiler;

import com.ingot.cloud.iam.domain.authorization.AuthorizationView;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.fasterxml.jackson.core.type.TypeReference;
import com.ingot.cloud.iam.infrastructure.persistence.RoleRepository;
import com.ingot.cloud.iam.application.authorization.evaluation.AuthorizationEvaluator;
import com.ingot.cloud.iam.infrastructure.serialization.IamJsonCodec;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.ActionGrant;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.FieldAccess;
import com.ingot.framework.commons.model.iam.FieldOperations;
import com.ingot.framework.commons.model.iam.MaskSpec;
import com.ingot.framework.commons.model.iam.ResourceFieldDefinition;
import com.ingot.framework.commons.model.iam.FieldMergeMode;
import com.ingot.framework.commons.model.iam.FieldVisibility;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.commons.model.iam.RoleKind;
import com.ingot.framework.commons.model.iam.extension.FieldPolicyDecision;
import com.ingot.framework.commons.model.iam.extension.ResolvedFieldRule;
import com.ingot.framework.commons.model.iam.IamAction;
import com.ingot.framework.commons.model.iam.extension.ResourceKey;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * <p>
 * 发布资源字段快照并按每条分配的精确操作范围编译字段授权。
 * </p>
 *
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class RoleFieldPermissionService {

    private static final FieldAccess HIDDEN = new FieldAccess(FieldVisibility.HIDDEN, false);

    private static final TypeReference<Map<String, ResourceFieldDefinition>> SNAPSHOT = new TypeReference<>() {
    };

    private final ResourceFieldMetadata metadata;

    private final RoleRepository roles;

    private final AuthorizationScopeTransportCompiler compiler;

    private final AuthorizationEvaluator evaluator;
    private final FieldManifestService manifests;
    private final org.springframework.beans.factory.ObjectProvider<com.ingot.framework.cache.spi.LayeredCache<String, FrozenVersions>> cache;

    /**
     * 对精确操作求值；写操作使用最新授权事实。
     * @param key 注册资源
     * @param actor 可信身份
     * @param action 实际读写操作
     * @return 本操作字段授权
     */
    public FieldPolicyDecision evaluate(ResourceKey key, AuthorizationContext actor, IamAction action) {
        return evaluateAll(key, actor, List.of(action)).get(action);
    }

    /**
     * 同一次授权视图批量计算精确读写操作，列表逐行只匹配已加载条款。
     * @param key 注册资源
     * @param actor 可信身份
     * @param actions 精确操作集合
     * @return 操作字段授权
     */
    public Map<IamAction, FieldPolicyDecision> evaluateAll(ResourceKey key, AuthorizationContext actor,
            List<IamAction> actions) {
        var view = evaluator.evaluateForExecution(actor,
                actions.stream().anyMatch(action -> action.getOperation().isMutating()));
        var values = evaluate(key, actor, view, actions.stream().map(IamAction::getCode).toList(),
                actions.stream().anyMatch(action -> action.getOperation().isMutating()));
        Map<IamAction, FieldPolicyDecision> result = new java.util.EnumMap<>(IamAction.class);
        actions.forEach(action -> result.put(action, values.get(action.getCode())));
        return Map.copyOf(result);
    }

    /** 敏感内容交付时重读授权、元数据和字段策略。 */
    public FieldPolicyDecision fresh(ResourceKey key,AuthorizationContext actor,IamAction action) {
        var view=evaluator.evaluateForExecution(actor,true);
        return evaluate(key,actor,view,List.of(action.getCode()),true).get(action.getCode());
    }

    /** 批量计算界面预览，操作包含写类别也不触发执行路径的 fresh 读取。 */
    public Map<IamAction, FieldPolicyDecision> previewAll(ResourceKey key, AuthorizationContext actor, List<IamAction> actions) {
        var view = evaluator.evaluate(actor);
        var values = evaluate(key, actor, view, actions.stream().map(IamAction::getCode).toList(), false);
        Map<IamAction, FieldPolicyDecision> result = new java.util.EnumMap<>(IamAction.class);
        actions.forEach(action -> result.put(action, values.get(action.getCode())));
        return Map.copyOf(result);
    }

    /**
     * 固化本次角色定义的全部可配置字段，拒绝未知资源及能力越界。
     * @param kind 角色种类
     * @param grants 完整操作授权
     * @param input 可空草稿
     * @return 字段快照；系统角色为空对象
     */
    public Map<String, ResourceFieldDefinition> freeze(RoleKind kind, List<ActionGrant> grants,
            Map<String, ResourceFieldDefinition> input) {
        if (kind != RoleKind.PLATFORM_CUSTOM && kind != RoleKind.TENANT_CUSTOM && kind != RoleKind.SHARED) {
            if (input != null && !input.isEmpty())
                throw new BizException(IamReasonCode.INVALID_ARGUMENT);
            return Map.of();
        }
        var ids = metadata.resourceIds(grants);
        var descriptors = metadata.load(ids);
        if (input != null && !ids.stream()
            .map(BigInteger::toString)
            .collect(java.util.stream.Collectors.toSet())
            .containsAll(input.keySet()))
            throw new BizException(IamReasonCode.INVALID_ARGUMENT);
        Map<String, ResourceFieldDefinition> result = new LinkedHashMap<>();
        for (var id : ids) {
            String key = id.toString();
            var descriptor = descriptors.get(key);
            var selected = input == null ? ResourceFieldDefinition.EMPTY : input.getOrDefault(key, ResourceFieldDefinition.EMPTY);
            if (descriptor == null) {
                if ((!selected.visibility().isEmpty() || !selected.operations().isEmpty()))
                    throw new BizException(IamReasonCode.INVALID_ARGUMENT);
                continue;
            }
            if (!descriptor.defaults().keySet().containsAll(selected.visibility().keySet())
                    || !descriptor.defaults().keySet().containsAll(selected.operations().keySet()))
                throw new BizException(IamReasonCode.INVALID_ARGUMENT);
            Map<String, FieldVisibility> visibility = new LinkedHashMap<>();
            Map<String, FieldOperations> operations = new LinkedHashMap<>();
            for (var field : descriptor.fields()) {
                var value = selected.visibility().getOrDefault(field.key(), descriptor.defaults().get(field.key()).visibility());
                var ability = selected.operations().getOrDefault(field.key(),
                        new FieldOperations(descriptor.defaults().get(field.key()).editable(), field.filterable()));
                if (value == null || !field.visibilities().contains(value)
                        || ability.editable() && (!field.editable() || value == FieldVisibility.HIDDEN)
                        || ability.filterable() && (!field.filterable() || value != FieldVisibility.FULL))
                    throw new BizException(IamReasonCode.INVALID_ARGUMENT);
                visibility.put(field.key(), value);
                operations.put(field.key(), ability);
            }
            if (!visibility.isEmpty())
                result.put(key, new ResourceFieldDefinition(visibility, operations));
        }
        return Map.copyOf(result);
    }

    /**
     * 读取固定版本字段快照；缺失快照拒绝求值。
     * @param json 数据库 JSON
     * @return 字段快照
     */
    public static Map<String, ResourceFieldDefinition> snapshot(String json) {
        if (json == null || json.isBlank() || "null".equals(json.trim()))
            throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
        return IamJsonCodec.read(json, SNAPSHOT);
    }

    /**
     * 在一次求值内批量读取版本，逐操作保留各来源范围而不拼接权限。
     * @param key 完整资源键
     * @param actor 可信身份
     * @param view 同次授权视图
     * @param actionCodes 精确操作
     * @return 按操作区分的字段结论
     */
    public Map<String, FieldPolicyDecision> evaluate(ResourceKey key, AuthorizationContext actor,
            AuthorizationView view, Collection<String> actionCodes) {
        return evaluate(key, actor, view, actionCodes, false);
    }

    /** 执行端显式选择服务器确定的 fresh 写模式，不能由浏览器指定。 */
    public Map<String, FieldPolicyDecision> evaluate(ResourceKey key, AuthorizationContext actor,
            AuthorizationView view, Collection<String> actionCodes, boolean fresh) {
        return evaluate(key, actor, view, actionCodes, fresh, false);
    }

    /**
     * 按当前角色快照求值。数据库里的空快照按资源默认值，显式快照缺少的字段仍隐藏。
     * @param key 完整资源键
     * @param actor 可信身份
     * @param view 同次授权视图
     * @param actionCodes 精确操作
     * @param fresh 写操作是否读取最新事实
     * @return 按操作区分的字段结论
     */
    public Map<String, FieldPolicyDecision> evaluateCurrent(ResourceKey key, AuthorizationContext actor,
            AuthorizationView view, Collection<String> actionCodes, boolean fresh) {
        return evaluate(key, actor, view, actionCodes, fresh, true);
    }

    /**
     * 成员策略只能在角色并集上限内再收紧。全部来源都是旧空快照时保持原策略。
     * @param policy 成员字段策略
     * @param view 同次授权视图
     * @param key 成员资源
     * @return 收紧后的策略
     */
    public FieldPolicyDecision constrain(FieldPolicyDecision policy, AuthorizationView view, ResourceKey key) {
        var entry = metadata.require(key, view.platformAdministrator());
        var ids = view.fieldSources().stream().map(source -> BigInteger.valueOf(source.revisionId())).distinct().toList();
        if (ids.isEmpty()) return policy;
        var rows = roles.findRevisions(ids);
        if (rows.size() != ids.size()) throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
        if (rows.stream().allMatch(row -> absent(row.getResourceFieldPermissions()))) return policy;
        Map<String, FieldAccess> union = new LinkedHashMap<>();
        Map<String, Boolean> editable = new LinkedHashMap<>();
        Map<String, Boolean> filterable = new LinkedHashMap<>();
        for (var row : rows) {
            if (absent(row.getResourceFieldPermissions())) {
                for (var field : policy.defaults().keySet()) {
                    var ceiling = policy.ceilings().getOrDefault(field, policy.defaults().get(field));
                    union.put(field, broader(union.get(field), ceiling));
                    var ability = policy.operations().getOrDefault(field, FieldOperations.NONE);
                    editable.merge(field, ability.editable() || ceiling.editable(), Boolean::logicalOr);
                    filterable.merge(field, ability.filterable(), Boolean::logicalOr);
                }
                continue;
            }
            var fields = snapshot(row.getResourceFieldPermissions()).getOrDefault(entry.id(), ResourceFieldDefinition.EMPTY);
            for (var field : policy.defaults().keySet()) {
                var visibility = fields.visibility().getOrDefault(field, FieldVisibility.HIDDEN);
                var ability = fields.operations().getOrDefault(field, FieldOperations.NONE);
                union.put(field, broader(union.get(field), new FieldAccess(visibility, ability.editable() && visibility != FieldVisibility.HIDDEN)));
                editable.merge(field, ability.editable(), Boolean::logicalOr);
                filterable.merge(field, ability.filterable(), Boolean::logicalOr);
            }
        }
        Map<String, FieldAccess> ceilings = new LinkedHashMap<>();
        Map<String, FieldOperations> operations = new LinkedHashMap<>();
        for (var field : policy.defaults().keySet()) {
            var cap = union.getOrDefault(field, HIDDEN);
            ceilings.put(field, stricter(policy.ceilings().get(field), cap));
            var ability = policy.operations().getOrDefault(field, FieldOperations.NONE);
            operations.put(field, new FieldOperations(
                    ability.editable() && editable.getOrDefault(field, false) && cap.visibility() != FieldVisibility.HIDDEN,
                    ability.filterable() && filterable.getOrDefault(field, false) && cap.visibility() == FieldVisibility.FULL));
        }
        return new FieldPolicyDecision(policy.defaults(), ceilings, policy.rules(), operations, policy.masks(), policy.mergeMode(), policy.expiresAt());
    }

    private Map<String, FieldPolicyDecision> evaluate(ResourceKey key, AuthorizationContext actor,
            AuthorizationView view, Collection<String> actionCodes, boolean fresh, boolean legacyDefaults) {
        var entry = fresh ? metadata.requireFresh(key, view.platformAdministrator()) : metadata.require(key, view.platformAdministrator());
        var descriptor = entry.descriptor();
        var sources = view.fieldSources().stream().filter(source -> actionCodes.contains(source.actionCode())).toList();
        String versionKey = IamJsonCodec.array(sources.stream().map(source -> BigInteger.valueOf(source.revisionId())).distinct().sorted().toList());
        Map<Long, Map<String, ResourceFieldDefinition>> versions = legacyDefaults
                ? loadCurrent(versionKey, entry.id(), descriptor)
                : loadFrozen(versionKey);
        var manifest = manifests.require(key);
        Map<String, FieldAccess> ceilings = new LinkedHashMap<>();
        Map<String, FieldAccess> hidden = new LinkedHashMap<>();
        for (var field : descriptor.fields()) {
            var visibility = field.visibilities()
                .stream()
                .max(Comparator.comparingInt(Enum::ordinal))
                .orElse(FieldVisibility.HIDDEN);
            ceilings.put(field.key(),
                    new FieldAccess(visibility, visibility != FieldVisibility.HIDDEN && field.editable()));
            hidden.put(field.key(), HIDDEN);
        }
        Map<String, MaskSpec> masks = new LinkedHashMap<>();
        descriptor.fields().stream().filter(field -> field.mask() != null).forEach(field -> masks.put(field.key(), field.mask()));
        Map<String, FieldPolicyDecision> result = new LinkedHashMap<>();
        for (var action : actionCodes) {
            var writable = manifest.bindings().stream().filter(binding -> action.equals(binding.actionCode())
                    && binding.use() == com.ingot.framework.commons.annotation.field.FieldUse.WRITE)
                    .map(com.ingot.framework.commons.model.iam.extension.FieldBindingManifest.Binding::fieldKey).collect(java.util.stream.Collectors.toSet());
            var filterable = manifest.bindings().stream().filter(binding -> action.equals(binding.actionCode())
                    && binding.use() == com.ingot.framework.commons.annotation.field.FieldUse.FILTER)
                    .map(com.ingot.framework.commons.model.iam.extension.FieldBindingManifest.Binding::fieldKey).collect(java.util.stream.Collectors.toSet());
            Map<String, FieldAccess> actionCeilings = new LinkedHashMap<>();
            ceilings.forEach((field, upper) -> actionCeilings.put(field, new FieldAccess(upper.visibility(), upper.editable() && writable.contains(field))));
            List<ResolvedFieldRule> rules = new ArrayList<>();
            Map<String, FieldOperations> operations = new LinkedHashMap<>();
            if (view.platformAdministrator() && view.actionCodes().contains(action)) {
                var scope = compiler.compile(actor, List.of(com.ingot.cloud.iam.domain.authorization.ScopeClause.universe()));
                descriptor.fields().forEach(field -> {
                    rules.add(new ResolvedFieldRule(field.key(), scope, new FieldAccess(FieldVisibility.FULL, field.editable())));
                    operations.put(field.key(), new FieldOperations(field.editable() && writable.contains(field.key()), field.filterable() && filterable.contains(field.key())));
                });
            }
            for (var source : sources) {
                if (!source.actionCode().equals(action) || source.clauses().isEmpty())
                    continue;
                if (!versions.containsKey(source.revisionId()))
                    throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
                var version = versions.get(source.revisionId());
                var fields = version.getOrDefault(entry.id(), ResourceFieldDefinition.EMPTY);
                var scope = compiler.compile(actor, source.clauses());
                for (var field : descriptor.fields()) {
                    var visibility = fields.visibility().getOrDefault(field.key(), FieldVisibility.HIDDEN);
                    var ability = fields.operations().getOrDefault(field.key(), FieldOperations.NONE);
                    rules.add(new ResolvedFieldRule(field.key(), scope,
                            new FieldAccess(visibility, ability.editable() && field.editable() && visibility != FieldVisibility.HIDDEN)));
                    var previous = operations.getOrDefault(field.key(), FieldOperations.NONE);
                    operations.put(field.key(), new FieldOperations(previous.editable() || ability.editable() && field.editable() && writable.contains(field.key()),
                            previous.filterable() || ability.filterable() && field.filterable() && filterable.contains(field.key())));
                }
            }
            var policy = new FieldPolicyDecision(hidden, actionCeilings, rules, operations, masks, FieldMergeMode.GRANTS, entry.expiresAt());
            var queryScope = compiler.compile(actor, view.scope(action).clauses());
            Map<String, FieldOperations> proven = new LinkedHashMap<>();
            operations.forEach((fieldKey, ability) -> {
                boolean filter = ability.filterable();
                if (filter) {
                    try { com.ingot.framework.authorization.FieldPolicyProcessor.requireOriginalLookup(policy, fieldKey, queryScope); }
                    catch (com.ingot.framework.authorization.SdkAuthorizationException denied) { filter = false; }
                }
                proven.put(fieldKey, new FieldOperations(ability.editable(), filter));
            });
            result.put(action, new FieldPolicyDecision(hidden, actionCeilings, rules, proven, masks, FieldMergeMode.GRANTS, entry.expiresAt()));
        }
        return Map.copyOf(result);
    }
    /** 固定角色版本只批量加载一次，解析产物不包含用户、原值或编译句柄。 */
    public FrozenVersions loadVersions(String key) {
        List<BigInteger> ids = IamJsonCodec.read(key, new TypeReference<List<BigInteger>>() { });
        if (ids == null) throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
        Map<Long, Map<String, ResourceFieldDefinition>> values = new LinkedHashMap<>();
        roles.findRevisions(ids).forEach(row -> values.put(row.getId().longValueExact(), snapshot(row.getResourceFieldPermissions())));
        if (values.size() != ids.size()) throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
        return new FrozenVersions(values);
    }

    private Map<Long, Map<String, ResourceFieldDefinition>> loadFrozen(String key) {
        var configured = cache.getIfAvailable();
        return (configured == null ? loadVersions(key) : configured.get(key)).values();
    }

    /** 当前角色缺失快照时用资源默认值填充该资源，显式 JSON 仍按快照求值。 */
    private Map<Long, Map<String, ResourceFieldDefinition>> loadCurrent(String key, String resourceId,
            com.ingot.framework.commons.model.iam.extension.ResourceDescriptor descriptor) {
        List<BigInteger> ids = IamJsonCodec.read(key, new TypeReference<List<BigInteger>>() { });
        if (ids == null) throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
        var defaults = defaultsOf(descriptor);
        Map<Long, Map<String, ResourceFieldDefinition>> values = new LinkedHashMap<>();
        roles.findRevisions(ids).forEach(row -> values.put(row.getId().longValueExact(), absent(row.getResourceFieldPermissions())
                ? Map.of(resourceId, defaults) : snapshot(row.getResourceFieldPermissions())));
        if (values.size() != ids.size()) throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
        return values;
    }

    private static ResourceFieldDefinition defaultsOf(com.ingot.framework.commons.model.iam.extension.ResourceDescriptor descriptor) {
        Map<String, FieldVisibility> visibility = new LinkedHashMap<>();
        Map<String, FieldOperations> operations = new LinkedHashMap<>();
        for (var field : descriptor.fields()) {
            var value = descriptor.defaults().get(field.key());
            visibility.put(field.key(), value.visibility());
            operations.put(field.key(), new FieldOperations(value.editable(), field.filterable()));
        }
        return new ResourceFieldDefinition(visibility, operations);
    }

    private static boolean absent(String json) {
        return json == null || json.isBlank() || "null".equals(json.trim());
    }

    private static FieldAccess broader(FieldAccess left, FieldAccess right) {
        if (left == null) return right;
        var visibility = left.visibility().ordinal() >= right.visibility().ordinal() ? left.visibility() : right.visibility();
        return new FieldAccess(visibility, (left.editable() || right.editable()) && visibility != FieldVisibility.HIDDEN);
    }

    private static FieldAccess stricter(FieldAccess left, FieldAccess right) {
        if (left == null) return right;
        if (right == null) return left;
        var visibility = left.visibility().ordinal() <= right.visibility().ordinal() ? left.visibility() : right.visibility();
        return new FieldAccess(visibility, left.editable() && right.editable() && visibility != FieldVisibility.HIDDEN);
    }

    /**
     * <p>不可变固定版本集合，可进入 L2；目标范围编译结果只留在请求内。</p>
     * @param values 版本 ID 到资源字段定义
     * @author jy
     * @since 1.0.0
     */
    public record FrozenVersions(Map<Long, Map<String, ResourceFieldDefinition>> values) {
        /** 防御复制两层索引。 */
        public FrozenVersions { values = values.entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                Map.Entry::getKey, entry -> Map.copyOf(entry.getValue()))); }
    }

}
