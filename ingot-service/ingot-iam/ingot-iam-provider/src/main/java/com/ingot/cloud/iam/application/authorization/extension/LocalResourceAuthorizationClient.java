package com.ingot.cloud.iam.application.authorization.extension;

import com.ingot.cloud.iam.infrastructure.persistence.AuthorizationScopeTransportCompiler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.ingot.cloud.iam.application.authorization.evaluation.AuthorizationEvaluator;
import com.ingot.cloud.iam.application.identity.CurrentIdentityService;
import com.ingot.cloud.iam.domain.organization.MemberResources;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.AuthorizationCandidateMapper;
import com.ingot.framework.authorization.AuthorizationAccess;
import com.ingot.framework.authorization.AuthorizationClient;
import com.ingot.framework.authorization.ResourceRegistry;
import com.ingot.framework.authorization.field.ClientFieldPolicyProvider;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.IamAction;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.commons.model.iam.extension.ActionDecision;
import com.ingot.framework.commons.model.iam.extension.AuthorizationDecision;
import com.ingot.framework.commons.model.iam.extension.AuthorizationRequest;
import com.ingot.framework.commons.model.iam.extension.ExecutionMode;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * <p>
 * v2本地求值，身份、准入、范围和字段均来自同一次可信请求。
 * </p>
 *
 * @author jy
 * @since 1.0.0
 */
@Service
@Primary
@RequiredArgsConstructor
public class LocalResourceAuthorizationClient implements AuthorizationClient {

    private final CurrentIdentityService identities;

    private final AuthorizationEvaluator evaluator;

    private final ResourceRegistry registry;

    private final AuthorizationScopeTransportCompiler compiler;

    private final RoleFieldPermissionService roleFields;

    private final AuthorizationCandidateMapper candidates;
    private final com.ingot.cloud.iam.application.policy.FieldAccessEvaluator tenantFields;
    private final ResourceFieldMetadata resources;
    private final com.ingot.cloud.iam.infrastructure.persistence.ObjectScopeCompiler objectScopes;

    private enum Purpose { EXECUTION, PREVIEW, FIELD_WRITE }

    @Override
    public AuthorizationDecision evaluate(AuthorizationRequest request) { return evaluate(request, Purpose.EXECUTION); }

    @Override
    public AuthorizationDecision preview(AuthorizationRequest request) { return evaluate(request, Purpose.PREVIEW); }

    /**
     * 本地字段门禁。事务内修改租户成员资料只消费本次权限、范围、期限和字段，用完即弃。
     * 预览、通用求值及对外决策仍生成完整版本。操作分类和写校验沿用 SDK。
     */
    public ClientFieldPolicyProvider fieldPolicies() {
        var client = new AuthorizationClient() {
            @Override
            public AuthorizationDecision evaluate(AuthorizationRequest request) {
                return LocalResourceAuthorizationClient.this.evaluate(request, Purpose.FIELD_WRITE);
            }

            @Override
            public AuthorizationDecision preview(AuthorizationRequest request) {
                return LocalResourceAuthorizationClient.this.preview(request);
            }
        };
        return new ClientFieldPolicyProvider(new AuthorizationAccess(client), registry);
    }

    private AuthorizationDecision evaluate(AuthorizationRequest request, Purpose purpose) {
        boolean preview = purpose == Purpose.PREVIEW;
        var actor = identities.requireDomain(request.resource().domain());
        var descriptor = registry.require(request.resource()).descriptor();
        Map<String, ExecutionMode> modes = new LinkedHashMap<>();
        descriptor.actions().forEach(a -> modes.put(a.code(), a.mode()));
        if (request.actionCodes().isEmpty() || request.actionCodes().stream().anyMatch(c -> !modes.containsKey(c)))
            throw new BizException(IamReasonCode.INVALID_ARGUMENT);
        // Catalog association is checked separately from the naming convention and the
        // provider descriptor.
        var metadata = candidates.actionMetadata(request.actionCodes());
        if (metadata.size() != request.actionCodes().stream().distinct().count() || metadata.stream()
            .anyMatch(a -> !a.applicationCode().equals(request.resource().applicationCode())
                    || !a.resourceCode().equals(request.resource().resourceCode())
                    || a.domain() != request.resource().domain()))
            throw new BizException(IamReasonCode.ACTION_DENIED);
        boolean fresh = request.fresh() || (!preview && request.actionCodes().stream()
                .anyMatch(code -> modes.get(code) == ExecutionMode.MUTATING));
        boolean permissionsOnly = purpose == Purpose.FIELD_WRITE && fresh && MemberResources.TENANT_MEMBER.equals(request.resource())
                && request.actionCodes().equals(List.of(IamAction.VALUE_TENANT_MEMBER_UPDATE))
                && TransactionSynchronizationManager.isActualTransactionActive();
        var view = permissionsOnly ? evaluator.tenantMemberPermissions(actor.context())
                : evaluator.evaluateForExecution(actor.context(), fresh);
        Map<String, com.ingot.framework.commons.model.iam.extension.FieldPolicyDecision> fieldDecisions = new LinkedHashMap<>();
        if (actor.context().domain() == com.ingot.framework.commons.model.iam.AuthorizationDomain.PLATFORM)
            fieldDecisions.putAll(roleFields.evaluate(request.resource(), actor.context(), view, request.actionCodes(), fresh));
        else if (resources.enrolled(request.resource())) {
            for (var code : request.actionCodes()) {
                var policy = tenantFields.decision(actor.context(), request.resource(), code,
                        objectScopes.members(actor.context(), view.scope(code)), !preview && modes.get(code) == ExecutionMode.MUTATING);
                fieldDecisions.put(code, tenantFields.currentOwner(actor.context()) ? policy
                        : roleFields.constrain(policy, view, request.resource()));
            }
        } else fieldDecisions.putAll(roleFields.evaluateCurrent(request.resource(), actor.context(), view, request.actionCodes(), fresh));
        Map<String, ActionDecision> actions = new LinkedHashMap<>();
        for (var code : request.actionCodes())
            actions.put(code, new ActionDecision(view.actionCodes().contains(code), view.governedCodes().contains(code),
                    compiler.compile(actor.context(), view.scope(code).clauses()), fieldDecisions.get(code)));
        return new AuthorizationDecision(request.resource(), actor.context(), actions, permissionsOnly ? null : view.version(),
                fieldDecisions.values().stream().map(com.ingot.framework.commons.model.iam.extension.FieldPolicyDecision::expiresAt)
                        .reduce(view.expiresAt(), com.ingot.framework.commons.model.iam.extension.FieldPolicyLifetime::earliest));
    }

}
