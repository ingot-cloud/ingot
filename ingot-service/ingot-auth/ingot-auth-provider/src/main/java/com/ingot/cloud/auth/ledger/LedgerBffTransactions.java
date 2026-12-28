package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import com.ingot.cloud.auth.api.model.dto.*;
import com.ingot.cloud.iam.api.model.dto.user.*;
import com.ingot.cloud.iam.api.rpc.RemoteIamOrganizationService;
import com.ingot.cloud.auth.service.biz.StrictOrganizationTokenVerifier;
import com.ingot.framework.commons.constants.BffConstants;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.commons.utils.FingerprintUtil;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import com.ingot.framework.security.oauth2.server.authorization.session.concurrency.SessionConcurrencyRule;
import lombok.RequiredArgsConstructor;

/**
 * <p>在Auth同一事务中维护BFF绑定、来源代次、会话替换、结果交付和注销，不以Redis进行身份CAS。</p>
 * @author jy
 * @since 1.0.0
 */
@RequiredArgsConstructor
public final class LedgerBffTransactions {
    private static final Pattern OPAQUE = Pattern.compile(BffConstants.OPAQUE_ID_REGEX);
    private static final int QUERY_BATCH = 1000;
    private static final String BINDING_PURPOSE = "bff-binding:";
    private static final String COOKIE_PURPOSE = "bff-cookie:";
    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();
    private final JdbcSecurityLedger ledger;
    private final LedgerAuthorizations authorizations;
    private final LedgerSwitchIssuance switches;
    private final StrictOrganizationTokenVerifier verifier;
    private final RemoteIamOrganizationService iam;
    private final LedgerBffSettings settings;
    private final LedgerBffCodec json = new LedgerBffCodec();
    private final LedgerOperationCodec operations = new LedgerOperationCodec();
    private final LedgerContextCodec contexts = new LedgerContextCodec();
    private volatile boolean compactPaused;

    void pauseCompaction() { compactPaused = true; }

    private boolean writeCompact(String appId) {
        return !compactPaused && settings.compactApps().contains(appId);
    }

    /** 仅接受在线账本为已交付会话生成的绑定。应用、客户端和管理域均由服务端确定。 */
    public boolean isRegisteredSession(OnlineToken online) {
        var binding = online.getSessionBinding();
        if (binding == null || binding.appId() == null || binding.sessionGeneration() == null) return false;
        var app = settings.apps().get(binding.appId());
        return app != null && matchesApp(app, online);
    }

    private static boolean matchesApp(LedgerBffSettings.App app, OnlineToken online) {
        return app.clientId() != null && app.clientId().equals(online.getClientId())
                && online.getAuthorizationContext() != null && online.getAuthorizationContext().domain() == app.domain();
    }

    /** 外部RPC只接受已知命令；已完成结果统一重验后交付，IAM及策略外呼不占行锁。 */
    public BffLedgerResult execute(BffLedgerCommand command) {
        if (command == null || command.getAction() == null) throw error(BffErrorCode.INVALID_REQUEST);
        LedgerBffSettings.App app = app(command.getAppId());
        Preflight checked = preflight(command, app);
        BffLedgerResult result = ledger.transaction(tx -> switch (command.getAction()) {
            case FIND_BINDING -> bindingResult(tx, command, false);
            case CREATE_BINDING -> createBinding(tx, command, app);
            case BINDING_TTL -> bindingResult(tx, command, false);
            case DELETE_BINDING -> deleteBinding(tx, command);
            case CREATE_TRANSACTION -> create(tx, command, app);
            case READ_TRANSACTION -> read(tx, command);
            case TRANSITION -> transition(tx, command);
            case REGISTER_ISSUANCE -> register(tx, command, app);
            case COMMIT -> commit(tx, command, app, checked);
            case READ_SESSION -> sessionResult(tx, command, app);
            case RECOVER_SESSION -> recoverSession(tx, command, app);
            case INSPECT_CANDIDATE -> inspectCandidate(command, app);
            case CONFIRM -> confirm(tx, command, app);
            case INVALIDATE -> invalidate(tx, command, app);
            case ENQUEUE_REVOKE -> discard(tx, command);
            case LOGOUT -> logout(tx, command, app);
        });
        return admitCompletedDelivery(command, app, result);
    }

    private BffLedgerResult admitCompletedDelivery(BffLedgerCommand command, LedgerBffSettings.App app, BffLedgerResult result) {
        if (result.getSession() == null || result.getTransaction() == null
                || result.getTransaction().getStage() != BffLoginStage.COMPLETED) return result;
        // 快速返回、外呼失败回退及锁等待后的completed分支也必须经过此出口。
        // 此时原提交事务已结束；IAM故障不能借“已完成”事实跳过账号门禁。
        String sid = result.getSession().getSid();
        validateRecoveryScopes(sid);
        requireRecoveryAccount(result.getSession().getUserId().toString(), result.getTransaction().getKind() == BffTransactionKind.LOGIN);
        return ledger.transaction(tx -> {
            validateRecoveryScopes(sid);
            var row = requireOperation(tx, command.getAppId(), id(command), command.getBindingId(), false, true);
            var current = transaction(row, operations.decode(row.payload()), command.getBindingId());
            if (current.getStage() != BffLoginStage.COMPLETED) throw error(BffErrorCode.RESULT_UNAVAILABLE);
            var actual = completed(tx, row, current, app);
            if (!sid.equals(actual.getSession().getSid())) throw error(BffErrorCode.CONTEXT_CHANGED);
            return actual;
        });
    }

    /** 用原已验证意图完成丢响应候选；不重签、不重验密码，GET仍保持只读。 */
    public void completeCandidate(String operationId) {
        BffLedgerCommand command = ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.OPERATION, operationId, false).orElse(null);
            if (row == null) return null;
            var data = operations.decode(row.payload());
            if (data.getIssued() == null || data.getTransactionJson() == null || data.getSessionJson() == null
                    || terminal(row.fields().get(LedgerField.STATUS))) return null;
            LoginTransaction original = json.decode(data.getTransactionJson(), LoginTransaction.class);
            BffSession candidate = json.decode(data.getSessionJson(), BffSession.class);
            candidate.setSid(data.getIssued().sid()); candidate.setAccessToken(data.getIssued().accessToken()); candidate.setRefreshToken(data.getIssued().refreshToken());
            var request = new BffLedgerCommand(); request.setAction(BffLedgerAction.COMMIT); request.setAppId(original.getAppId());
            request.setBindingId(original.getBindingId()); request.setId(operationId); request.setTransaction(original); request.setSession(candidate);
            return request;
        });
        if (command != null) execute(command);
    }

    private Preflight preflight(BffLedgerCommand command, LedgerBffSettings.App app) {
        if (command.getAction() == BffLedgerAction.CREATE_TRANSACTION && command.getTransaction() != null
                && command.getTransaction().getKind() == BffTransactionKind.ORGANIZATION_SWITCH) {
            BffSession source = ledger.transaction(tx -> session(tx, command.getAppId(), command.getTransaction().getSourceSessionId(), app));
            if (source == null) throw error(BffErrorCode.TOKEN_INVALID);
            verifier.verify(proof(source));
            require(iam.sessionIdentity(new SessionIdentityQuery(source.getUserId().toString(), AuthorizationDomain.TENANT,
                    command.getTransaction().getTargetTenantId(), false)));
        }
        if (command.getAction() == BffLedgerAction.RECOVER_SESSION) {
            BffSession result = ledger.transaction(tx -> recoveryResult(tx, command, app));
            validateRecoveryScopes(result.getSid());
            var original = ledger.transaction(tx -> requireOperation(tx, command.getAppId(), command.getContextVersion(),
                    command.getBindingId(), false, true));
            var kind = transaction(original, operations.decode(original.payload()), command.getBindingId()).getKind();
            requireRecoveryAccount(result.getUserId().toString(), kind == BffTransactionKind.LOGIN);
            return new Preflight(null, null);
        }
        if (command.getAction() != BffLedgerAction.COMMIT) return new Preflight(null, null);
        try { return commitPreflight(command, app); }
        catch (RuntimeException failure) {
            // 后台可能在外呼期间完成本操作并退休来源。仅重新确认原绑定下的COMPLETED事实，
            // 统一交付门禁还将重验凭据/账号及当前结果，不能借此恢复失效凭据。
            var current = ledger.transaction(tx -> requireOperation(tx, command.getAppId(), id(command), command.getBindingId(), false, true));
            if (BffLoginStage.COMPLETED.getValue().equals(current.fields().get(LedgerField.STATUS))) return new Preflight(null, null);
            throw failure;
        }
    }

    private Preflight commitPreflight(BffLedgerCommand command, LedgerBffSettings.App app) {
        String id = id(command);
        var op = ledger.transaction(tx -> requireOperation(tx, command.getAppId(), id, command.getBindingId(), false, true));
        if (BffLoginStage.COMPLETED.getValue().equals(op.fields().get(LedgerField.STATUS))) return new Preflight(null, null);
        if (terminal(op.fields().get(LedgerField.STATUS))) throw error(BffErrorCode.TRANSACTION_CONFLICT);
        var data = operations.decode(op.payload());
        var original = json.decode(data.getTransactionJson(), LoginTransaction.class);
        String sid = op.fields().get(LedgerField.RESULT_SID);
        var request = command.getSession();
        if (sid == null || request == null || !sid.equals(request.getSid())) throw error(BffErrorCode.TRANSACTION_CONFLICT);
        OnlineToken candidate = authorizations.candidate(sid, request.getAccessToken()).orElseThrow(() -> error(BffErrorCode.TOKEN_INVALID));
        if (original.getKind() == BffTransactionKind.ORGANIZATION_SWITCH) {
            BffSession source = ledger.transaction(tx -> session(tx, command.getAppId(), original.getSourceSessionId(), app));
            if (source == null) throw error(BffErrorCode.CONTEXT_CHANGED);
            verifier.verify(proof(source));
        }
        var identity = require(iam.sessionIdentity(new SessionIdentityQuery(candidate.getUserId().toString(), app.domain(),
                candidate.getTenantId() == null ? null : candidate.getTenantId().toString(), original.getKind() == BffTransactionKind.LOGIN)));
        var rule = authorizations.activationRule(sid);
        var ticket = original.getKind() == BffTransactionKind.LOGIN ? authorizations.prepareLogin(sid, op) : null;
        return new Preflight(rule, identity, ticket);
    }

    private BffLedgerResult bindingResult(JdbcSecurityLedger tx, BffLedgerCommand command, boolean lock) {
        var result = new BffLedgerResult();
        if (!valid(command.getBindingId())) return result;
        var row = tx.read(LedgerTable.BINDING, bindingKey(command.getAppId(), command.getBindingId()), lock).orElse(null);
        if (row != null && row.expiresAt().isAfter(tx.now())) {
            result.setBinding(json.decode(row.payload(), AuthBinding.class));
            result.setValue(Math.max(0, row.expiresAt().getEpochSecond() - tx.now().getEpochSecond()));
        }
        return result;
    }
    private BffLedgerResult createBinding(JdbcSecurityLedger tx, BffLedgerCommand command, LedgerBffSettings.App app) {
        AuthBinding binding = command.getBinding();
        if (binding == null || !command.getAppId().equals(binding.getAppId()) || !valid(binding.getBindingId()) || !valid(binding.getCsrfToken()))
            throw error(BffErrorCode.INVALID_REQUEST);
        var row = new LedgerEntry(bindingKey(command.getAppId(), binding.getBindingId()), 0, tx.now().plusSeconds(settings.transactionSeconds()), json.encode(binding),
                Map.of(LedgerField.APP_ID, command.getAppId(), LedgerField.CLIENT_ID, app.clientId(), LedgerField.DOMAIN, app.domain().getValue(), LedgerField.SLOT_EPOCH, "0"));
        var result = new BffLedgerResult(); result.setAccepted(tx.insert(LedgerTable.BINDING, row)); return result;
    }
    private BffLedgerResult deleteBinding(JdbcSecurityLedger tx, BffLedgerCommand command) {
        var binding = requireBinding(tx, command.getAppId(), command.getBindingId(), true);
        if (binding.fields().containsKey(LedgerField.CURRENT_CONTEXT)) throw error(BffErrorCode.CONTEXT_CHANGED);
        expireBinding(tx, binding);
        return accepted();
    }
    private BffLedgerResult create(JdbcSecurityLedger tx, BffLedgerCommand command, LedgerBffSettings.App app) {
        var value = command.getTransaction();
        if (value != null && value.getKind() == BffTransactionKind.ORGANIZATION_SWITCH && !tx.organizationSwitchAllowed())
            throw error(BffErrorCode.ORGANIZATION_SWITCH_DISABLED);
        if (value == null || !valid(value.getTransactionId()) || !command.getAppId().equals(value.getAppId())
                || value.getDomain() != app.domain() || value.getStage() != BffLoginStage.LOGIN || value.getVersion() != 0)
            throw error(BffErrorCode.INVALID_REQUEST);
        var binding = requireBinding(tx, command.getAppId(), value.getBindingId(), true);
        long count = all(tx, LedgerTable.OPERATION, Map.of(LedgerField.BINDING_DIGEST, binding.id())).stream()
                .filter(row -> !terminal(row.fields().get(LedgerField.STATUS)) && row.expiresAt().isAfter(tx.now())).count();
        if (count >= settings.maxActive()) throw error(BffErrorCode.LOGIN_CAPACITY);
        String sourceRoot = binding.fields().get(LedgerField.CURRENT_CONTEXT);
        long sourceGeneration = 0;
        if (sourceRoot != null) sourceGeneration = Long.parseLong(tx.read(LedgerTable.CONTEXT, sourceRoot, false)
                .orElseThrow(() -> error(BffErrorCode.CONTEXT_CHANGED)).fields().get(LedgerField.GENERATION));
        var data = new LedgerOperationData(); data.setSourceRootId(sourceRoot); data.setSourceGeneration(sourceGeneration);
        data.setSourceBindingEpoch(Long.parseLong(binding.fields().get(LedgerField.SLOT_EPOCH))); data.setSessionTtlSeconds(settings.sessionSeconds());
        value.setSourceRootId(sourceRoot); value.setSourceGeneration(sourceGeneration); value.setSourceBindingEpoch(data.getSourceBindingEpoch());
        value.setExpiresAt(Math.min(value.getExpiresAt(), tx.now().plusSeconds(settings.transactionSeconds()).getEpochSecond()));
        if (!valid(value.getResultSessionId())) value.setResultSessionId(random());
        var fields = new EnumMap<LedgerField, String>(LedgerField.class);
        fields.put(LedgerField.CLIENT_ID, app.clientId()); fields.put(LedgerField.BINDING_DIGEST, binding.id());
        fields.put(LedgerField.STATUS, BffLoginStage.LOGIN.getValue()); fields.put(LedgerField.GENERATION, Long.toString(sourceGeneration)); fields.put(LedgerField.LEASE_FENCE, "0");
        if (sourceRoot != null) fields.put(LedgerField.ROOT_ID, sourceRoot);
        if (value.getKind() == BffTransactionKind.ORGANIZATION_SWITCH) {
            if (app.domain() != AuthorizationDomain.TENANT) throw error(BffErrorCode.INVALID_REQUEST);
            var source = session(tx, command.getAppId(), value.getSourceSessionId(), app);
            if (source == null || !Objects.equals(source.getSid(), value.getSourceSid()) || !Objects.equals(source.getTransactionId(), value.getSourceContextVersion())
                    || !Objects.equals(source.getUserId(), value.getSourceUserId())) throw error(BffErrorCode.CONTEXT_CHANGED);
            var request = new TenantSwitchIssueRequest(proof(source), value.getTargetTenantId(), value.getIssuedSid());
            data.setSwitchRequest(request); fields.put(LedgerField.REQUEST_DIGEST, switches.digest(request)); fields.put(LedgerField.RESULT_SID, value.getIssuedSid());
            value.setExpiresAt(Math.min(value.getExpiresAt(), source.getExpiresAt()));
        } else if (!valid(value.getState()) || !valid(value.getCodeVerifier())) throw error(BffErrorCode.INVALID_REQUEST);
        data.setTransactionJson(json.encode(value));
        if (writeCompact(value.getAppId())) {
            data.setCompactOnCommit(true);
            fields.putIfAbsent(LedgerField.REQUEST_DIGEST, tx.digest("bff-login-request", data.getTransactionJson()));
        }
        if (!tx.insert(LedgerTable.OPERATION, new LedgerEntry(value.getTransactionId(), 0, Instant.ofEpochSecond(value.getExpiresAt()), operations.encode(data), fields)))
            throw error(BffErrorCode.TRANSACTION_CONFLICT);
        if (value.getKind() == BffTransactionKind.LOGIN) {
            if (!tx.insert(LedgerTable.TOKEN, new LedgerEntry(tx.digest(LedgerTokenKind.BFF_STATE.getValue(), value.getState()), 0,
                    Instant.ofEpochSecond(value.getExpiresAt()), value.getTransactionId(), Map.of(LedgerField.FAMILY_ID, value.getTransactionId(),
                            LedgerField.TOKEN_TYPE, LedgerTokenKind.BFF_STATE.getValue(), LedgerField.STATUS, LedgerCredentialStatus.PENDING.getValue())))) throw error(BffErrorCode.TRANSACTION_CONFLICT);
        }
        replace(tx, LedgerTable.BINDING, binding, later(binding.expiresAt(), Instant.ofEpochSecond(value.getExpiresAt())), binding.payload(), binding.fields());
        return transactionResult(value);
    }
    private BffLedgerResult read(JdbcSecurityLedger tx, BffLedgerCommand command) {
        var row = requireOperation(tx, command.getAppId(), id(command), command.getBindingId(), false, true);
        return transactionResult(transaction(row, operations.decode(row.payload()), command.getBindingId()));
    }
    private BffLedgerResult transition(JdbcSecurityLedger tx, BffLedgerCommand command) {
        var input = command.getTransaction();
        var row = requireOperation(tx, command.getAppId(), id(command), command.getBindingId(), true, true);
        var data = operations.decode(row.payload());
        var current = transaction(row, data, command.getBindingId());
        if (current.getStage() == BffLoginStage.COMPLETED) return completed(tx, row, current, app(command.getAppId()));
        if (current.getVersion() != command.getExpectedVersion() || current.getStage() != command.getExpectedStage()
                || input == null || input.getVersion() != current.getVersion() + 1 || !immutable(current, input)) throw error(BffErrorCode.TRANSACTION_CONFLICT);
        if (!transitionAllowed(current.getStage(), input.getStage())) throw error(BffErrorCode.TRANSACTION_CONFLICT);
        var fields = fields(row); fields.put(LedgerField.STATUS, input.getStage().getValue());
        data.setTransactionJson(json.encode(input));
        if (command.getSession() != null) data.setSessionJson(json.encode(command.getSession()));
        if (terminal(input.getStage().getValue())) clearFailed(data, input);
        replace(tx, LedgerTable.OPERATION, row, row.expiresAt(), operations.encode(data), fields);
        return transactionResult(input);
    }
    private BffLedgerResult register(JdbcSecurityLedger tx, BffLedgerCommand command, LedgerBffSettings.App app) {
        var row = requireOperation(tx, command.getAppId(), id(command), command.getBindingId(), true, true);
        var data = operations.decode(row.payload());
        var current = transaction(row, data, command.getBindingId());
        if (current.getStage() == BffLoginStage.COMPLETED) return completed(tx, row, current, app);
        if (terminal(row.fields().get(LedgerField.STATUS))) throw error(BffErrorCode.TRANSACTION_CONFLICT);
        if (command.getSession() == null || command.getTransaction() == null || current.getVersion() != command.getTransaction().getVersion()
                || !immutable(current, command.getTransaction()) || current.getStage() != command.getTransaction().getStage()
                || !current.getResultSessionId().equals(command.getSession().getSessionId())) throw error(BffErrorCode.TRANSACTION_CONFLICT);
        BffSession preliminary = command.getSession();
        if (!current.getAppId().equals(preliminary.getAppId()) || !current.getBindingId().equals(preliminary.getBindingId())
                || !current.getTransactionId().equals(preliminary.getTransactionId()) || !app.clientId().equals(preliminary.getClientId())
                || !app.domain().getValue().equals(preliminary.getDomain())) throw error(BffErrorCode.BINDING_MISMATCH);
        if (current.getKind() == BffTransactionKind.ORGANIZATION_SWITCH
                && (!Objects.equals(current.getSourceFingerprint(), preliminary.getFingerprint())
                    || current.getSourceFingerprintMode() != preliminary.getFingerprintMode()
                    || !current.getTargetTenantId().equals(preliminary.getTenantId()))) throw error(BffErrorCode.BINDING_MISMATCH);
        if (row.fields().containsKey(LedgerField.RESULT_SID)) preliminary.setSid(row.fields().get(LedgerField.RESULT_SID));
        data.setSessionJson(json.encode(preliminary));
        data.setTransactionJson(json.encode(command.getTransaction()));
        replace(tx, LedgerTable.OPERATION, row, row.expiresAt(), operations.encode(data), row.fields());
        var result = transactionResult(current); result.setSession(preliminary); return result;
    }
    private BffLedgerResult commit(JdbcSecurityLedger tx, BffLedgerCommand command, LedgerBffSettings.App app, Preflight checked) {
        String operationId = id(command);
        // 在绑定/root之前按稳定顺序取得相关撤销范围锁。
        var observed = requireOperation(tx, command.getAppId(), operationId, command.getBindingId(), false, true);
        var observedData = operations.decode(observed.payload());
        var observedTx = transaction(observed, observedData, command.getBindingId());
        if (observedTx.getStage() == BffLoginStage.COMPLETED) return completed(tx, observed, observedTx, app);
        var sids = new ArrayList<String>(); sids.add(observed.fields().get(LedgerField.RESULT_SID));
        if (observedTx.getSourceSid() != null) sids.add(observedTx.getSourceSid());
        authorizations.lockSessionScopes(tx, sids);
        var binding = requireBinding(tx, command.getAppId(), command.getBindingId(), true);
        // 范围/绑定锁等待期间，另一执行者可能已经提交本操作。先认领同一既有结果，
        // 再判断来源CAS，避免把本操作自己的slot/generation推进误判为其他身份覆盖。
        var latest = requireOperation(tx, command.getAppId(), operationId, command.getBindingId(), false, true);
        var latestTx = transaction(latest, operations.decode(latest.payload()), command.getBindingId());
        if (latestTx.getStage() == BffLoginStage.COMPLETED) return completed(tx, latest, latestTx, app);
        if (Long.parseLong(binding.fields().get(LedgerField.SLOT_EPOCH)) != observedData.getSourceBindingEpoch()
                || !Objects.equals(binding.fields().get(LedgerField.CURRENT_CONTEXT), observedData.getSourceRootId())) throw error(BffErrorCode.CONTEXT_CHANGED);
        LedgerEntry sourceRoot = observedData.getSourceRootId() == null ? null : tx.read(LedgerTable.CONTEXT, observedData.getSourceRootId(), true).orElseThrow(() -> error(BffErrorCode.CONTEXT_CHANGED));
        if (sourceRoot != null && Long.parseLong(sourceRoot.fields().get(LedgerField.GENERATION)) != observedData.getSourceGeneration()) throw error(BffErrorCode.CONTEXT_CHANGED);
        var row = requireOperation(tx, command.getAppId(), operationId, command.getBindingId(), true, true);
        var data = operations.decode(row.payload());
        var current = transaction(row, data, command.getBindingId());
        if (current.getStage() == BffLoginStage.COMPLETED) return completed(tx, row, current, app);
        if (data.getIssued() == null || data.getSessionJson() == null) throw error(BffErrorCode.RESULT_UNAVAILABLE);
        if (terminal(row.fields().get(LedgerField.STATUS))) throw error(BffErrorCode.TRANSACTION_CONFLICT);
        BffSession supplied = command.getSession();
        if (supplied == null || !current.getResultSessionId().equals(supplied.getSessionId())
                || !data.getIssued().sid().equals(supplied.getSid()) || !data.getIssued().accessToken().equals(supplied.getAccessToken())) throw error(BffErrorCode.TRANSACTION_CONFLICT);
        var pending = tx.read(LedgerTable.SESSION, supplied.getSid(), true).orElseThrow(() -> error(BffErrorCode.RESULT_UNAVAILABLE));
        String rootId = pending.fields().get(LedgerField.ROOT_ID);
        var root = tx.read(LedgerTable.CONTEXT, rootId, true).orElseThrow(() -> error(BffErrorCode.RESULT_UNAVAILABLE));
        var online = authorizations.candidate(supplied.getSid(), supplied.getAccessToken()).orElseThrow(() -> error(BffErrorCode.TOKEN_INVALID));
        if (!matchesApp(app, online)) throw error(BffErrorCode.TOKEN_INVALID);
        String sourceTenantId = null;
        long generation = 0; long bindingEpoch = Math.addExact(data.getSourceBindingEpoch(), 1);
        if (current.getKind() == BffTransactionKind.ORGANIZATION_SWITCH) {
            if (sourceRoot == null || !rootId.equals(sourceRoot.id()) || !LedgerLifecycle.ACTIVE.getValue().equals(sourceRoot.fields().get(LedgerField.STATUS))) throw error(BffErrorCode.CONTEXT_CHANGED);
            var source = session(tx, command.getAppId(), current.getSourceSessionId(), app);
            if (source == null || !current.getSourceSid().equals(source.getSid()) || !current.getSourceContextVersion().equals(source.getTransactionId())) throw error(BffErrorCode.CONTEXT_CHANGED);
            var actual = authorizations.findById(source.getSid());
            if (actual == null || !actual.getAccessToken().getToken().getTokenValue().equals(source.getAccessToken())) throw error(BffErrorCode.TOKEN_INVALID);
            sourceTenantId = source.getTenantId();
            generation = Math.addExact(data.getSourceGeneration(), 1); bindingEpoch = data.getSourceBindingEpoch();
            authorizations.retire(tx, tx.read(LedgerTable.SESSION, source.getSid(), true).orElseThrow(), LedgerLifecycle.RETIRED);
            eraseClosedResult(tx, sourceRoot);
        } else if (sourceRoot != null && !sourceRoot.id().equals(rootId)) closeRoot(tx, sourceRoot);
        Instant deadline = earlier(data.getIssued().expiresAt(), Instant.ofEpochSecond(supplied.getExpiresAt()));
        deadline = earlier(deadline, online.getExpiresAt());
        if (!deadline.isAfter(tx.now()) || checked.rule() == null || checked.identity() == null) throw error(BffErrorCode.RESULT_UNAVAILABLE);
        BffSession result = json.decode(data.getSessionJson(), BffSession.class);
        result.setAppId(command.getAppId()); result.setBindingId(current.getBindingId()); result.setTransactionId(operationId);
        result.setSid(supplied.getSid()); result.setAccessToken(data.getIssued().accessToken()); result.setRefreshToken(data.getIssued().refreshToken());
        result.setRootId(rootId); result.setGeneration(generation); result.setBindingEpoch(bindingEpoch);
        result.setUserId(online.getUserId()); result.setClientId(app.clientId()); result.setDomain(app.domain().getValue());
        result.setTenantId(online.getTenantId() == null ? null : online.getTenantId().toString());
        result.setCreatedAt(tx.now().getEpochSecond()); result.setExpiresAt(deadline.getEpochSecond());
        result.setRecoveryExpiresAt(earlier(deadline, tx.now().plusSeconds(settings.recoverySeconds())).getEpochSecond());
        if (current.getKind() == BffTransactionKind.LOGIN) authorizations.confirmLogin(tx, pending, row, checked.ticket());
        authorizations.activate(tx, result.getSid(), rootId, generation, deadline, checked.rule(), checked.identity());
        var context = new LedgerContextData(); context.setAppId(command.getAppId()); context.setBindingDigest(binding.id()); context.setBindingEpoch(bindingEpoch);
        context.setOperationId(operationId); context.setRecoveryExpiresAt(Instant.ofEpochSecond(result.getRecoveryExpiresAt()));
        var rootFields = fields(root); rootFields.put(LedgerField.APP_ID, command.getAppId()); rootFields.put(LedgerField.DOMAIN, app.domain().getValue());
        rootFields.put(LedgerField.CURRENT_SID, result.getSid()); rootFields.put(LedgerField.GENERATION, Long.toString(generation));
        rootFields.put(LedgerField.STATUS, LedgerLifecycle.ACTIVE.getValue()); rootFields.put(LedgerField.ABSOLUTE_EXPIRES_AT, deadline.toString());
        replace(tx, LedgerTable.CONTEXT, root, deadline, contexts.encode(context), rootFields);
        var bindFields = fields(binding); bindFields.put(LedgerField.CURRENT_CONTEXT, rootId); bindFields.put(LedgerField.SLOT_EPOCH, Long.toString(bindingEpoch));
        replace(tx, LedgerTable.BINDING, binding, later(binding.expiresAt(), deadline), binding.payload(), bindFields);
        boolean compact = Boolean.TRUE.equals(data.getCompactOnCommit()) && writeCompact(command.getAppId());
        String cookieDigest = cookieKey(command.getAppId(), result.getSessionId());
        String payload = compact ? LedgerBffPayloads.encodeCookie(result, binding.id()) : json.encode(result);
        if (!tx.insert(LedgerTable.TOKEN, new LedgerEntry(cookieDigest, 0, deadline, payload,
                Map.of(LedgerField.ROOT_ID, rootId, LedgerField.SID, result.getSid(), LedgerField.FAMILY_ID, operationId,
                        LedgerField.GENERATION, Long.toString(generation), LedgerField.TOKEN_TYPE, LedgerTokenKind.BFF_COOKIE.getValue(), LedgerField.STATUS, LedgerCredentialStatus.ACTIVE.getValue())))) throw error(BffErrorCode.TRANSACTION_CONFLICT);
        current.setStage(BffLoginStage.COMPLETED); current.setVersion(current.getVersion() + 1); current.setIssuedSid(result.getSid()); current.setResultSessionId(result.getSessionId());
        current.setRecoveryExpiresAt(result.getRecoveryExpiresAt()); current.setAuthCookie(null); current.setAllows(null); current.setCodeVerifier(null); current.setState(null);
        String completed;
        if (compact) {
            completed = LedgerBffPayloads.encodeResult(current, result, cookieDigest,
                    tx.digest(LedgerTokenKind.ACCESS.getValue(), result.getAccessToken()));
        } else {
            data.setTransactionJson(json.encode(current));
            data.setSessionJson(json.encode(result));
            completed = operations.encode(data);
        }
        var opFields = fields(row); opFields.put(LedgerField.STATUS, BffLoginStage.COMPLETED.getValue()); opFields.put(LedgerField.RECOVERY_EXPIRES_AT, context.getRecoveryExpiresAt().toString());
        replace(tx, LedgerTable.OPERATION, row, row.expiresAt(), completed, opFields);
        if (current.getKind() == BffTransactionKind.ORGANIZATION_SWITCH) LedgerAuditOutbox.switched(tx, current, sourceTenantId);
        var response = transactionResult(current); response.setSession(result); response.setAccepted(true); return response;
    }
    private void requireRecoveryAccount(String accountId, boolean initialLogin) {
        try {
            if (!Boolean.TRUE.equals(require(iam.recoveryAccount(new RecoveryAccountQuery(accountId, initialLogin)))))
                throw error(BffErrorCode.TOKEN_INVALID);
        } catch (BizException invalid) {
            var reason = com.ingot.framework.commons.model.iam.IamReasonCode.find(invalid.getCode());
            if (reason == com.ingot.framework.commons.model.iam.IamReasonCode.IDENTITY_INVALID) throw error(BffErrorCode.TOKEN_INVALID);
            if (reason == com.ingot.framework.commons.model.iam.IamReasonCode.PASSWORD_CHANGE_REQUIRED) throw error(BffErrorCode.PASSWORD_CHANGE_REQUIRED);
            throw invalid;
        } catch (com.ingot.framework.feign.exception.InFeignException invalid) {
            var reason = com.ingot.framework.commons.model.iam.IamReasonCode.find(invalid.getCode());
            if (reason == com.ingot.framework.commons.model.iam.IamReasonCode.IDENTITY_INVALID) throw error(BffErrorCode.TOKEN_INVALID);
            if (reason == com.ingot.framework.commons.model.iam.IamReasonCode.PASSWORD_CHANGE_REQUIRED) throw error(BffErrorCode.PASSWORD_CHANGE_REQUIRED);
            throw invalid;
        }
    }
    private void validateRecoveryScopes(String sid) {
        try { ledger.transaction(tx -> {
            var authorization = authorizations.findById(sid);
            if (authorization == null || authorization.getAttribute(LedgerCredentialAdmission.PROOF_ATTRIBUTE) == null)
                throw error(BffErrorCode.TOKEN_INVALID);
            authorizations.lockSessionScopes(tx, List.of(sid)); return null;
        }); }
        catch (org.springframework.security.authentication.BadCredentialsException
                | org.springframework.security.oauth2.core.OAuth2AuthenticationException invalid) { throw error(BffErrorCode.TOKEN_INVALID); }
    }
    private BffSession recoveryResult(JdbcSecurityLedger tx, BffLedgerCommand command, LedgerBffSettings.App app) {
        var operation = requireOperation(tx, command.getAppId(), command.getContextVersion(), command.getBindingId(), false, true);
        if (!BffLoginStage.COMPLETED.getValue().equals(operation.fields().get(LedgerField.STATUS))) throw error(BffErrorCode.RESULT_UNAVAILABLE);
        var data = operations.decode(operation.payload());
        if (!Objects.equals(command.getId(), recoverableId(operation, data, command.getAppId())))
            throw error(BffErrorCode.BINDING_MISMATCH);
        BffSession result = session(tx, command.getAppId(), command.getId(), app);
        verifyResult(tx, operation, data, result);
        if (result == null || !Objects.equals(command.getBindingId(), result.getBindingId()) || !fingerprint(result, command))
            throw error(BffErrorCode.RESULT_UNAVAILABLE);
        return result;
    }
    private BffLedgerResult recoverSession(JdbcSecurityLedger tx, BffLedgerCommand command, LedgerBffSettings.App app) {
        BffSession observed = recoveryResult(tx, command, app);
        validateRecoveryScopes(observed.getSid());
        BffSession result = recoveryResult(tx, command, app);
        var response = accepted(); response.setSession(result); return response;
    }
    /** 入口先锁绑定、根，再按实际 AT 复核当前账本。这里没有任何交付或恢复分支。 */
    public FileSession.Result fileSession(FileSession.Request request,
            java.util.function.BiFunction<String, OnlineToken, AuthorityIdentity> verify) {
        var app = app(request.appId());
        return ledger.transaction(tx -> {
            String key = cookieKey(request.appId(), request.sessionId());
            var cookie = tx.read(LedgerTable.TOKEN, key, false).orElseThrow(() -> error(BffErrorCode.TOKEN_INVALID));
            var compact = LedgerBffPayloads.cookie(cookie);
            var seen = cookieView(cookie, compact, request.sessionId());
            var fields = cookie.fields();
            if (!request.appId().equals(seen.getAppId()) || !request.sessionId().equals(seen.getSessionId())
                    || !LedgerCredentialStatus.ACTIVE.getValue().equals(fields.get(LedgerField.STATUS))
                    || !LedgerTokenKind.BFF_COOKIE.getValue().equals(fields.get(LedgerField.TOKEN_TYPE))
                    || !Objects.equals(seen.getRootId(), fields.get(LedgerField.ROOT_ID))
                    || !Objects.equals(seen.getSid(), fields.get(LedgerField.SID))
                    || !Objects.equals(seen.getTransactionId(), fields.get(LedgerField.FAMILY_ID))
                    || !Long.toString(seen.getGeneration()).equals(fields.get(LedgerField.GENERATION)))
                throw error(BffErrorCode.TOKEN_INVALID);
            var binding = tx.read(LedgerTable.BINDING, bindingDigest(seen, compact), true)
                    .orElseThrow(() -> error(BffErrorCode.TOKEN_INVALID));
            var root = tx.read(LedgerTable.CONTEXT, seen.getRootId(), true)
                    .orElseThrow(() -> error(BffErrorCode.TOKEN_INVALID));
            var delivery = contexts.decode(root.payload());
            if (!root.id().equals(binding.fields().get(LedgerField.CURRENT_CONTEXT))
                    || !Long.toString(seen.getBindingEpoch()).equals(binding.fields().get(LedgerField.SLOT_EPOCH))
                    || delivery.getDeliveredAt() == null || !request.appId().equals(delivery.getAppId())
                    || !binding.id().equals(delivery.getBindingDigest()) || seen.getBindingEpoch() != delivery.getBindingEpoch()
                    || !Objects.equals(seen.getTransactionId(), delivery.getOperationId())
                    || !cookie.equals(tx.read(LedgerTable.TOKEN, key, true).orElse(null))) throw error(BffErrorCode.TOKEN_INVALID);
            var facts = new BffLedgerCommand();
            facts.setClientIp(request.clientIp());
            facts.setUserAgent(request.userAgent());
            facts.setDeviceFingerprint(request.deviceFingerprint());
            if (seen.getFingerprint() == null || !fingerprint(seen, facts)) throw error(BffErrorCode.TOKEN_INVALID);
            if (app.domain() == AuthorizationDomain.TENANT && !Objects.equals(request.contextVersion(), delivery.getOperationId()))
                throw error(BffErrorCode.CONTEXT_CHANGED);
            var state = authorizations.currentBff(tx, seen, binding.id(),
                    earlier(cookie.expiresAt(), binding.expiresAt())).orElseThrow(() -> error(BffErrorCode.TOKEN_INVALID));
            if (compact != null) restoreIdentity(seen, binding, state.online());
            var token = state.authorization().getAccessToken().getToken();
            var who = verify.apply(token.getTokenValue(), state.online());
            if (!app.clientId().equals(seen.getClientId()) || !app.clientId().equals(who.clientId())
                    || !app.domain().getValue().equals(seen.getDomain()) || !seen.getUserId().equals(who.userId())
                    || !Objects.equals(seen.getTenantId(), Objects.toString(who.tenantId(), null))
                    || !new FileSession.Binding(request.appId(), Long.toString(seen.getGeneration()), request.contextVersion())
                        .equals(who.sessionBinding())) throw error(BffErrorCode.TOKEN_INVALID);
            var until = Collections.min(List.of(cookie.expiresAt(), binding.expiresAt(), root.expiresAt(),
                    token.getExpiresAt(), who.expiresAt(), Instant.ofEpochSecond(seen.getExpiresAt())));
            if (!until.isAfter(tx.now())) throw error(BffErrorCode.TOKEN_INVALID);
            return new FileSession.Result(request.requestId(), request.appId(), seen.getDomain(), who.clientId(),
                    who.sid(), who.userId().toString(), who.userType(), seen.getTenantId(), request.contextVersion(),
                    Long.toString(seen.getGeneration()), token.getTokenValue(), until.toString());
        });
    }

    /** Gateway 只读中继。验签和账本核验必须属于同一次读取，不能外传候选或未提交的身份。 */
    public BffLedgerResult relay(BffLedgerCommand command,
                                 java.util.function.BiFunction<String, OnlineToken, AuthorityIdentity> verify) {
        if (command.getAction() != BffLedgerAction.READ_SESSION) throw error(BffErrorCode.INVALID_REQUEST);
        var app = app(command.getAppId());
        return ledger.transaction(tx -> sessionResult(tx, command, app, Objects.requireNonNull(verify)));
    }

    private BffLedgerResult sessionResult(JdbcSecurityLedger tx, BffLedgerCommand command, LedgerBffSettings.App app) {
        return sessionResult(tx, command, app, null);
    }

    private BffLedgerResult sessionResult(JdbcSecurityLedger tx, BffLedgerCommand command, LedgerBffSettings.App app,
            java.util.function.BiFunction<String, OnlineToken, AuthorityIdentity> verify) {
        var response = new BffLedgerResult();
        var value = session(tx, command.getAppId(), command.getId(), app, (token, online) -> {
            if (verify != null) response.setRelayIdentity(verify.apply(token, online));
        });
        if (value != null) {
            if (!fingerprint(value, command)) throw error(BffErrorCode.TOKEN_INVALID);
            if (command.isConfirmDelivery()) confirmDelivery(tx, value);
        }
        response.setSession(value); response.setAccepted(value != null); return response;
    }
    private BffLedgerResult inspectCandidate(BffLedgerCommand command, LedgerBffSettings.App app) {
        var supplied = command.getSession();
        if (supplied == null || supplied.getSid() == null || supplied.getAccessToken() == null) throw error(BffErrorCode.INVALID_REQUEST);
        var online = authorizations.candidate(supplied.getSid(), supplied.getAccessToken()).orElseThrow(() -> error(BffErrorCode.TOKEN_INVALID));
        if (!matchesApp(app, online)) throw error(BffErrorCode.TOKEN_INVALID);
        var value = json.decode(json.encode(supplied), BffSession.class);
        value.setUserId(online.getUserId()); value.setTenantId(online.getTenantId() == null ? null : online.getTenantId().toString());
        value.setClientId(app.clientId()); value.setAppId(command.getAppId()); value.setDomain(app.domain().getValue());
        value.setExpiresAt(Math.min(value.getExpiresAt(), online.getExpiresAt().getEpochSecond()));
        var result = accepted(); result.setSession(value); return result;
    }
    private BffLedgerResult confirm(JdbcSecurityLedger tx, BffLedgerCommand command, LedgerBffSettings.App app) {
        String cookie = command.getSession() == null ? command.getId() : command.getSession().getSessionId();
        var current = session(tx, command.getAppId(), cookie, app);
        if (current == null) return new BffLedgerResult();
        if (!fingerprint(current, command)) throw error(BffErrorCode.TOKEN_INVALID);
        confirmDelivery(tx, current); return accepted();
    }
    private void confirmDelivery(JdbcSecurityLedger tx, BffSession current) {
        var root = tx.read(LedgerTable.CONTEXT, current.getRootId(), true).orElseThrow(() -> error(BffErrorCode.RESULT_UNAVAILABLE));
        var context = contexts.decode(root.payload());
        if (!current.getSid().equals(root.fields().get(LedgerField.CURRENT_SID)) || !current.getTransactionId().equals(context.getOperationId())) throw error(BffErrorCode.CONTEXT_CHANGED);
        if (context.getDeliveredAt() != null) return;
        if (!context.getRecoveryExpiresAt().isAfter(tx.now())) throw error(BffErrorCode.RESULT_UNAVAILABLE);
        context.setDeliveredAt(tx.now()); replace(tx, LedgerTable.CONTEXT, root, root.expiresAt(), contexts.encode(context), root.fields());
        var operation = tx.read(LedgerTable.OPERATION, current.getTransactionId(), true).orElseThrow();
        var fields = fields(operation); fields.put(LedgerField.DELIVERED_AT, context.getDeliveredAt().toString());
        replace(tx, LedgerTable.OPERATION, operation, operation.expiresAt(), operation.payload(), fields);
    }
    private BffLedgerResult invalidate(JdbcSecurityLedger tx, BffLedgerCommand command, LedgerBffSettings.App app) {
        if (command.getSession() == null) return accepted();
        var cookie = tx.read(LedgerTable.TOKEN, cookieKey(command.getAppId(), command.getSession().getSessionId()), true).orElse(null);
        if (cookie == null) return accepted();
        var root = tx.read(LedgerTable.CONTEXT, cookie.fields().get(LedgerField.ROOT_ID), true).orElse(null);
        if (root != null && Objects.equals(cookie.fields().get(LedgerField.SID), root.fields().get(LedgerField.CURRENT_SID))) closeRoot(tx, root);
        return accepted();
    }
    private BffLedgerResult discard(JdbcSecurityLedger tx, BffLedgerCommand command) {
        if (command.getSession() == null) return accepted();
        String operationId = command.getSession().getTransactionId();
        var op = tx.read(LedgerTable.OPERATION, operationId, false).orElse(null);
        if (op == null || BffLoginStage.COMPLETED.getValue().equals(op.fields().get(LedgerField.STATUS))) return accepted();
        if (!command.getSession().getSid().equals(op.fields().get(LedgerField.RESULT_SID))) throw error(BffErrorCode.TRANSACTION_CONFLICT);
        var pending = tx.read(LedgerTable.SESSION, command.getSession().getSid(), true).orElse(null);
        if (pending != null && LedgerLifecycle.PENDING.getValue().equals(pending.fields().get(LedgerField.STATUS))) authorizations.retire(tx, pending, LedgerLifecycle.REVOKED);
        return accepted();
    }
    private BffLedgerResult logout(JdbcSecurityLedger tx, BffLedgerCommand command, LedgerBffSettings.App app) {
        var result = accepted();
        if (!valid(command.getBindingId())) { result.setClearCookies(true); return result; }
        String requestBinding = bindingKey(command.getAppId(), command.getBindingId());
        var observed = tx.read(LedgerTable.BINDING, requestBinding, false).orElse(null);
        if (observed == null) { result.setClearCookies(true); return result; }
        String targetRoot = null;
        String targetBinding = requestBinding;
        if (valid(command.getContextVersion())) {
            var op = tx.read(LedgerTable.OPERATION, command.getContextVersion(), false).orElse(null);
            BffSession captured = op == null ? null : logoutResult(tx, op);
            if (op == null || !requestBinding.equals(op.fields().get(LedgerField.BINDING_DIGEST))) {
                if (!logoutCookieProof(tx, command, app, op, captured)) {
                    var binding = tx.read(LedgerTable.BINDING, requestBinding, true).orElseThrow(() -> error(BffErrorCode.CONTEXT_CHANGED));
                    if (captured != null && captured.getRootId() != null && inactiveLogoutRoot(tx, captured.getRootId())) return result;
                    if (captured == null && binding.fields().get(LedgerField.CURRENT_CONTEXT) == null
                            && session(tx, command.getAppId(), command.getOldSessionId(), app) == null) {
                        cancelBindingOperations(tx, binding.id()); expireBinding(tx, binding); return result;
                    }
                    throw error(BffErrorCode.CONTEXT_CHANGED);
                }
                targetBinding = op.fields().get(LedgerField.BINDING_DIGEST);
            }
            if (captured != null) {
                if (!fingerprint(captured, command)) throw error(BffErrorCode.TOKEN_INVALID);
                targetRoot = captured.getRootId();
            } else if (observed.fields().get(LedgerField.CURRENT_CONTEXT) != null) throw error(BffErrorCode.CONTEXT_CHANGED);
        } else if (observed.fields().get(LedgerField.CURRENT_CONTEXT) != null) {
            targetRoot = observed.fields().get(LedgerField.CURRENT_CONTEXT);
            var current = tx.read(LedgerTable.CONTEXT, targetRoot, false).orElse(null);
            if (current != null && LedgerLifecycle.ACTIVE.getValue().equals(current.fields().get(LedgerField.STATUS))
                    && (current.expiresAt() == null || current.expiresAt().isAfter(tx.now()))) throw error(BffErrorCode.CONTEXT_CHANGED);
        }
        // 两个绑定都先按稳定顺序加锁，避免交错Cookie请求形成相反锁序。
        var locked = new HashMap<String, LedgerEntry>();
        for (String key : new TreeSet<>(List.of(requestBinding, targetBinding)))
            locked.put(key, tx.read(LedgerTable.BINDING, key, true).orElseThrow(() -> error(BffErrorCode.CONTEXT_CHANGED)));
        if (targetRoot != null) {
            var root = tx.read(LedgerTable.CONTEXT, targetRoot, true).orElse(null);
            if (root != null) closeRoot(tx, root);
        }
        var original = locked.get(targetBinding);
        if (Objects.equals(original.fields().get(LedgerField.CURRENT_CONTEXT), targetRoot)) {
            cancelBindingOperations(tx, original.id()); expireBinding(tx, original);
            result.setClearCookies(requestBinding.equals(targetBinding));
        }
        return result;
    }
    private boolean inactiveLogoutRoot(JdbcSecurityLedger tx, String id) {
        var root = tx.read(LedgerTable.CONTEXT, id, false).orElse(null);
        return root == null || !LedgerLifecycle.ACTIVE.getValue().equals(root.fields().get(LedgerField.STATUS))
                || (root.expiresAt() != null && !root.expiresAt().isAfter(tx.now()));
    }
    private BffSession logoutResult(JdbcSecurityLedger tx, LedgerEntry operation) {
        var data = operations.decode(operation.payload());
        if (data.getCompletion() == null)
            return data.getSessionJson() == null ? null : json.decode(data.getSessionJson(), BffSession.class);
        // 历史结果只能按加密引用找到原 Cookie 索引，不需要重建已擦除的值。
        var ref = data.getCompletion().reference();
        var row = tx.read(LedgerTable.TOKEN, ref.cookieDigest(), false)
                .orElseThrow(() -> error(BffErrorCode.RESULT_UNAVAILABLE));
        var cookie = LedgerBffPayloads.cookie(row);
        if (cookie == null || !cookie.bindingDigest().equals(operation.fields().get(LedgerField.BINDING_DIGEST)))
            throw error(BffErrorCode.RESULT_UNAVAILABLE);
        var result = cookie.view(row, null);
        ref.verify(operation, result);
        return result;
    }
    private boolean logoutCookieProof(JdbcSecurityLedger tx, BffLedgerCommand command, LedgerBffSettings.App app,
            LedgerEntry operation, BffSession captured) {
        if (operation == null || captured == null || captured.getRootId() == null || !valid(command.getOldSessionId())) return false;
        var credential = tx.read(LedgerTable.TOKEN, cookieKey(command.getAppId(), command.getOldSessionId()), false).orElse(null);
        if (credential == null || !LedgerTokenKind.BFF_COOKIE.getValue().equals(credential.fields().get(LedgerField.TOKEN_TYPE))) return false;
        var compact = LedgerBffPayloads.cookie(credential);
        var proof = cookieView(credential, compact, command.getOldSessionId());
        // 这是只可关闭原root的历史Cookie证明，不能被用于读取、切换或恢复身份。
        return command.getOldSessionId().equals(proof.getSessionId()) && command.getAppId().equals(proof.getAppId())
                && app.clientId().equals(proof.getClientId()) && app.domain().getValue().equals(proof.getDomain())
                && Objects.equals(proof.getSid(), credential.fields().get(LedgerField.SID))
                && Objects.equals(proof.getRootId(), credential.fields().get(LedgerField.ROOT_ID))
                && captured.getRootId().equals(proof.getRootId())
                && operation.fields().get(LedgerField.BINDING_DIGEST).equals(bindingDigest(proof, compact))
                && fingerprint(proof, command);
    }
    private BffSession session(JdbcSecurityLedger tx, String appId, String cookieId, LedgerBffSettings.App app) {
        return session(tx, appId, cookieId, app, (token, online) -> { });
    }

    private BffSession session(JdbcSecurityLedger tx, String appId, String cookieId, LedgerBffSettings.App app,
                               java.util.function.BiConsumer<String, OnlineToken> verified) {
        if (!valid(cookieId)) return null;
        var credential = tx.read(LedgerTable.TOKEN, cookieKey(appId, cookieId), false).orElse(null);
        if (credential == null || credential.expiresAt() == null
                || !LedgerCredentialStatus.ACTIVE.getValue().equals(credential.fields().get(LedgerField.STATUS))) return null;
        if (!LedgerTokenKind.BFF_COOKIE.getValue().equals(credential.fields().get(LedgerField.TOKEN_TYPE))) return null;
        var compact = LedgerBffPayloads.cookie(credential);
        var value = cookieView(credential, compact, cookieId);
        if (!appId.equals(value.getAppId()) || !cookieId.equals(value.getSessionId())) return null;
        var binding = tx.read(LedgerTable.BINDING, bindingDigest(value, compact), false).orElse(null);
        if (binding == null || binding.expiresAt() == null
                || !value.getRootId().equals(binding.fields().get(LedgerField.CURRENT_CONTEXT))
                || value.getBindingEpoch() != Long.parseLong(binding.fields().get(LedgerField.SLOT_EPOCH))) return null;
        // 在授权范围复核完成后，用同一个最新数据库时间校验 Cookie、浏览器绑定与实际 AT。
        Instant deadline = earlier(credential.expiresAt(), binding.expiresAt());
        var state = authorizations.currentBff(tx, value, binding.id(), deadline).orElse(null);
        if (state == null || !app.clientId().equals(value.getClientId())
                || !app.domain().getValue().equals(value.getDomain())) return null;
        if (compact != null) restoreIdentity(value, binding, state.online());
        var authorization = state.authorization();
        String actual = authorization.getAccessToken().getToken().getTokenValue();
        verified.accept(actual, state.online());
        value.setAccessToken(actual); value.setRefreshToken(authorization.getRefreshToken() == null ? null : authorization.getRefreshToken().getToken().getTokenValue());
        return value;
    }
    private BffSession cookieView(LedgerEntry row, LedgerBffPayloads.Cookie compact, String raw) {
        return compact == null ? json.decode(row.payload(), BffSession.class) : compact.view(row, raw);
    }

    private String bindingDigest(BffSession value, LedgerBffPayloads.Cookie compact) {
        return compact == null ? bindingKey(value.getAppId(), value.getBindingId()) : compact.bindingDigest();
    }

    private void restoreIdentity(BffSession value, LedgerEntry binding, OnlineToken online) {
        var auth = json.decode(binding.payload(), AuthBinding.class);
        if (!value.getAppId().equals(auth.getAppId()) || !binding.id().equals(bindingKey(value.getAppId(), auth.getBindingId()))
                || !value.getClientId().equals(online.getClientId()) || !value.getSid().equals(online.getSid()))
            throw error(BffErrorCode.TOKEN_INVALID);
        value.setBindingId(auth.getBindingId());
        value.setUserId(online.getUserId());
        value.setTenantId(Objects.toString(online.getTenantId(), null));
    }

    private LoginTransaction transaction(LedgerEntry row, LedgerOperationData data, String rawBinding) {
        if (data.getCompletion() != null) return data.getCompletion().transaction(row, rawBinding);
        if (data.getTransactionJson() == null) throw error(BffErrorCode.BINDING_MISMATCH);
        return json.decode(data.getTransactionJson(), LoginTransaction.class);
    }

    private String recoverableId(LedgerEntry row, LedgerOperationData data, String appId) {
        var completion = data.getCompletion();
        if (completion == null) return json.decode(data.getSessionJson(), BffSession.class).getSessionId();
        if (completion.erased() || !valid(completion.recoverableCookie())
                || !completion.reference().cookieDigest().equals(cookieKey(appId, completion.recoverableCookie()))
                || !appId.equals(completion.reference().appId())
                || !row.fields().containsKey(LedgerField.RECOVERY_EXPIRES_AT)) throw error(BffErrorCode.RESULT_UNAVAILABLE);
        return completion.recoverableCookie();
    }

    private void verifyResult(JdbcSecurityLedger tx, LedgerEntry operation, LedgerOperationData data, BffSession actual) {
        if (actual == null || !operation.id().equals(actual.getTransactionId())
                || !actual.getSid().equals(operation.fields().get(LedgerField.RESULT_SID))
                || !bindingKey(actual.getAppId(), actual.getBindingId()).equals(operation.fields().get(LedgerField.BINDING_DIGEST)))
            throw error(BffErrorCode.RESULT_UNAVAILABLE);
        if (data.getCompletion() != null) {
            var ref = data.getCompletion().reference();
            ref.verify(operation, actual);
            // 当前令牌已在 currentBff 校验。轮换后还须确认原 AT 索引仍属于原结果，不用历史 AT 授权。
            if (!ref.accessDigest().equals(tx.digest(LedgerTokenKind.ACCESS.getValue(), actual.getAccessToken()))) {
                var original = tx.read(LedgerTable.TOKEN, ref.accessDigest(), false)
                        .orElseThrow(() -> error(BffErrorCode.RESULT_UNAVAILABLE));
                if (!ref.ownsAccess(original, actual.getSid()))
                    throw error(BffErrorCode.RESULT_UNAVAILABLE);
            }
        }
        if (!Instant.parse(operation.fields().get(LedgerField.RECOVERY_EXPIRES_AT)).isAfter(tx.now()))
            throw error(BffErrorCode.TRANSACTION_EXPIRED);
    }

    private BffLedgerResult completed(JdbcSecurityLedger tx, LedgerEntry row, LoginTransaction value, LedgerBffSettings.App app) {
        var data = operations.decode(row.payload());
        var actual = session(tx, value.getAppId(), recoverableId(row, data, value.getAppId()), app);
        verifyResult(tx, row, data, actual);
        var result = transactionResult(value); result.setSession(actual); result.setAccepted(true); return result;
    }
    private LedgerEntry requireBinding(JdbcSecurityLedger tx, String appId, String raw, boolean lock) {
        if (!valid(raw)) throw error(BffErrorCode.BINDING_MISMATCH);
        var binding = tx.read(LedgerTable.BINDING, bindingKey(appId, raw), lock).orElseThrow(() -> error(BffErrorCode.BINDING_MISMATCH));
        if (!binding.expiresAt().isAfter(tx.now())) throw error(BffErrorCode.BINDING_MISMATCH);
        return binding;
    }
    private LedgerEntry requireOperation(JdbcSecurityLedger tx, String appId, String id, String rawBinding, boolean lock, boolean checkTime) {
        var binding = requireBinding(tx, appId, rawBinding, false);
        var row = tx.read(LedgerTable.OPERATION, id, lock).orElseThrow(() -> error(BffErrorCode.TRANSACTION_EXPIRED));
        if (!binding.id().equals(row.fields().get(LedgerField.BINDING_DIGEST))) throw error(BffErrorCode.BINDING_MISMATCH);
        var data = operations.decode(row.payload());
        if (!appId.equals(transaction(row, data, rawBinding).getAppId())) throw error(BffErrorCode.BINDING_MISMATCH);
        Instant deadline = BffLoginStage.COMPLETED.getValue().equals(row.fields().get(LedgerField.STATUS))
                ? Instant.parse(row.fields().get(LedgerField.RECOVERY_EXPIRES_AT)) : row.expiresAt();
        if (checkTime && !deadline.isAfter(tx.now())) throw error(BffErrorCode.TRANSACTION_EXPIRED);
        return row;
    }
    private void closeRoot(JdbcSecurityLedger tx, LedgerEntry root) {
        if (!LedgerLifecycle.REVOKED.getValue().equals(root.fields().get(LedgerField.STATUS))) {
            var fields = fields(root); fields.put(LedgerField.STATUS, LedgerLifecycle.REVOKED.getValue());
            replace(tx, LedgerTable.CONTEXT, root, root.expiresAt(), root.payload(), fields);
        }
        for (LedgerEntry row : all(tx, LedgerTable.SESSION, Map.of(LedgerField.ROOT_ID, root.id()))) {
            if (!LedgerLifecycle.REVOKED.getValue().equals(row.fields().get(LedgerField.STATUS))) authorizations.retire(tx, row, LedgerLifecycle.REVOKED, com.ingot.framework.commons.model.security.SessionRevokeReason.USER_LOGOUT, null);
        }
        eraseClosedResult(tx, root);
    }

    /** 退出或组织切换已使该结果不可恢复，只擦除原操作中的可逆 Cookie。 */
    private void eraseClosedResult(JdbcSecurityLedger tx, LedgerEntry root) {
        if (compactPaused || !root.fields().containsKey(LedgerField.APP_ID)) return;
        var context = contexts.decode(root.payload());
        var row = tx.read(LedgerTable.OPERATION, context.getOperationId(), true).orElse(null);
        if (row == null || !LedgerBffPayloads.compact(row.payload())) return;
        var value = LedgerBffPayloads.completion(row.payload());
        if (!root.id().equals(value.reference().rootId())
                || !Objects.equals(root.fields().get(LedgerField.CURRENT_SID), row.fields().get(LedgerField.RESULT_SID))
                || !Objects.equals(context.getBindingDigest(), row.fields().get(LedgerField.BINDING_DIGEST)))
            throw error(BffErrorCode.CONTEXT_CHANGED);
        LedgerBffPayloads.erase(tx, row, value);
    }

    /** 先收敛未交付候选，再对同一代完成态执行密文 CAS。 */
    boolean eraseExpired(JdbcSecurityLedger tx, LedgerEntry observed) {
        if (compactPaused || !LedgerBffPayloads.compact(observed.payload())) return false;
        var value = LedgerBffPayloads.completion(observed.payload());
        if (value.erased()) return false;
        var ref = value.reference();
        if (!ref.cookieDigest().equals(cookieKey(ref.appId(), value.recoverableCookie())))
            throw new IllegalStateException("Unverified BFF cookie");
        var cookie = tx.read(LedgerTable.TOKEN, ref.cookieDigest(), false).orElseThrow();
        var descriptor = Objects.requireNonNull(LedgerBffPayloads.cookie(cookie));
        ref.verify(observed, descriptor.view(cookie, null));
        String sid = observed.fields().get(LedgerField.RESULT_SID);
        if (!descriptor.bindingDigest().equals(observed.fields().get(LedgerField.BINDING_DIGEST)))
            throw new IllegalStateException("Unverified recovery binding");
        var expiry = Instant.parse(observed.fields().get(LedgerField.RECOVERY_EXPIRES_AT));
        if (expiry.isAfter(tx.now())) return false;
        var session = tx.read(LedgerTable.SESSION, sid, false).orElseThrow();
        if (!ref.rootId().equals(session.fields().get(LedgerField.ROOT_ID)))
            throw new IllegalStateException("Unverified recovery session");
        var root = tx.read(LedgerTable.CONTEXT, ref.rootId(), false).orElseThrow();
        var access = tx.read(LedgerTable.TOKEN, ref.accessDigest(), false).orElseThrow();
        if (tx.read(LedgerTable.BINDING, descriptor.bindingDigest(), false).isEmpty()
                || !ref.ownsAccess(access, sid))
            throw new IllegalStateException("Unverified recovery ownership");
        boolean active = LedgerLifecycle.ACTIVE.getValue().equals(session.fields().get(LedgerField.STATUS));
        if (active) {
            var delivery = contexts.decode(root.payload());
            if (!observed.id().equals(delivery.getOperationId()) || !sid.equals(root.fields().get(LedgerField.CURRENT_SID))
                    || !descriptor.bindingDigest().equals(delivery.getBindingDigest())
                    || descriptor.bindingEpoch() != delivery.getBindingEpoch()
                    || !expiry.equals(delivery.getRecoveryExpiresAt())
                    || !Objects.equals(observed.fields().get(LedgerField.DELIVERED_AT),
                            Objects.toString(delivery.getDeliveredAt(), null))) {
                // 交付或切换并发推进时，本轮观察值可能已经过时。
                if (!observed.equals(tx.read(LedgerTable.OPERATION, observed.id(), false).orElse(null))) return false;
                throw new IllegalStateException("Unverified recovery delivery");
            }
        }
        if (active && !observed.fields().containsKey(LedgerField.DELIVERED_AT)) {
            authorizations.expireUndelivered(tx, session);
            var current = tx.read(LedgerTable.SESSION, sid, false).orElseThrow();
            if (LedgerLifecycle.ACTIVE.getValue().equals(current.fields().get(LedgerField.STATUS))) return false;
        }
        var locked = tx.read(LedgerTable.OPERATION, observed.id(), true).orElse(null);
        if (!observed.equals(locked)) return false;
        LedgerBffPayloads.erase(tx, locked, value);
        return true;
    }

    /** 签发后失联的候选只关闭观察到的版本。并发完成或仍在有效期内时保留原意图。 */
    void expireCandidate(JdbcSecurityLedger tx, LedgerEntry session, LedgerEntry observed) {
        if (observed.expiresAt().isAfter(tx.now())) return;
        authorizations.revokeObserved(session.id(), session.version());
        var after = tx.read(LedgerTable.SESSION, session.id(), false).orElseThrow();
        if (!LedgerLifecycle.REVOKED.getValue().equals(after.fields().get(LedgerField.STATUS))) return;
        var op = tx.read(LedgerTable.OPERATION, observed.id(), true).orElse(null);
        if (!observed.equals(op) || terminal(op.fields().get(LedgerField.STATUS))) return;
        var data = operations.decode(op.payload());
        if (!Boolean.TRUE.equals(data.getCompactOnCommit()) || data.getIssued() == null
                || !session.id().equals(data.getIssued().sid())
                || !session.id().equals(op.fields().get(LedgerField.RESULT_SID))) return;
        closeCandidate(tx, op, data, BffLoginStage.EXPIRED);
    }

    /** 已按过期索引锁定原行。仅关闭等待浏览器且未登记候选的登录，不推断在途或未知结果。 */
    boolean expireUnissuedLogin(JdbcSecurityLedger tx, LedgerEntry row, Instant now) {
        var fields = row.fields();
        String status = fields.get(LedgerField.STATUS);
        if (!BffLoginStage.LOGIN.getValue().equals(status) && !BffLoginStage.SELECT_TENANT.getValue().equals(status))
            return false;
        if (row.expiresAt() == null || !row.expiresAt().isBefore(now) || fields.containsKey(LedgerField.RESULT_SID)
                || fields.containsKey(LedgerField.RECOVERY_EXPIRES_AT) || fields.containsKey(LedgerField.DELIVERED_AT)
                || fields.containsKey(LedgerField.LEASE_UNTIL) || !fields.containsKey(LedgerField.LEASE_FENCE)) return false;
        var data = operations.decode(row.payload());
        if (data.getIssued() != null || data.getCompletion() != null || data.getSessionJson() != null
                || data.getSwitchRequest() != null || data.getTransactionJson() == null) return false;
        var value = json.decode(data.getTransactionJson(), LoginTransaction.class);
        if (value.getKind() != BffTransactionKind.LOGIN || value.getStage() == null || !status.equals(value.getStage().getValue())
                || !row.id().equals(value.getTransactionId()) || value.getLeaseUntil() >= now.getEpochSecond()
                || !row.expiresAt().equals(Instant.ofEpochSecond(value.getExpiresAt()))
                || !valid(value.getBindingId()) || !valid(value.getState())
                || !bindingKey(value.getAppId(), value.getBindingId()).equals(fields.get(LedgerField.BINDING_DIGEST))) return false;
        if (tx.read(LedgerTable.BINDING, fields.get(LedgerField.BINDING_DIGEST), true)
                .filter(binding -> Objects.equals(value.getAppId(), binding.fields().get(LedgerField.APP_ID))).isEmpty()) return false;
        var state = tx.read(LedgerTable.TOKEN, tx.digest(LedgerTokenKind.BFF_STATE.getValue(), value.getState()), true).orElse(null);
        if (state == null || !row.id().equals(state.payload()) || !row.expiresAt().equals(state.expiresAt())
                || !row.id().equals(state.fields().get(LedgerField.FAMILY_ID))
                || !LedgerTokenKind.BFF_STATE.getValue().equals(state.fields().get(LedgerField.TOKEN_TYPE))
                || !LedgerCredentialStatus.PENDING.getValue().equals(state.fields().get(LedgerField.STATUS))) return false;
        closeCandidate(tx, row, data, BffLoginStage.EXPIRED);
        return true;
    }

    private void cancelBindingOperations(JdbcSecurityLedger tx, String binding) {
        for (LedgerEntry row : all(tx, LedgerTable.OPERATION, Map.of(LedgerField.BINDING_DIGEST, binding))) {
            if (!terminal(row.fields().get(LedgerField.STATUS))) {
                closeCandidate(tx, row, operations.decode(row.payload()), BffLoginStage.FAILED);
            }
        }
    }
    private void closeCandidate(JdbcSecurityLedger tx, LedgerEntry row, LedgerOperationData data, BffLoginStage stage) {
        var value = json.decode(data.getTransactionJson(), LoginTransaction.class);
        value.setStage(stage);
        value.setVersion(value.getVersion() + 1);
        data.setTransactionJson(json.encode(value));
        clearFailed(data, value);
        var fields = fields(row);
        fields.put(LedgerField.STATUS, stage.getValue());
        fields.put(LedgerField.LEASE_FENCE, Long.toString(Math.addExact(Long.parseLong(fields.get(LedgerField.LEASE_FENCE)), 1)));
        replace(tx, LedgerTable.OPERATION, row, row.expiresAt(), operations.encode(data), fields);
    }

    private void clearFailed(LedgerOperationData data, LoginTransaction value) {
        if (!Boolean.TRUE.equals(data.getCompactOnCommit())) return;
        value.setCodeVerifier(null);
        value.setState(null);
        value.setAuthCookie(null);
        value.setAllows(null);
        value.setResultSessionId(null);
        value.setSourceSessionId(null);
        data.setTransactionJson(json.encode(value));
        data.setSessionJson(null);
        data.setIssued(null);
        data.setSwitchRequest(null);
    }

    private void expireBinding(JdbcSecurityLedger tx, LedgerEntry binding) {
        var fields = fields(binding); fields.remove(LedgerField.CURRENT_CONTEXT);
        fields.put(LedgerField.SLOT_EPOCH, Long.toString(Math.addExact(Long.parseLong(fields.get(LedgerField.SLOT_EPOCH)), 1)));
        replace(tx, LedgerTable.BINDING, binding, tx.now(), binding.payload(), fields);
    }
    private boolean fingerprint(BffSession value, BffLedgerCommand command) {
        if (value.getFingerprint() == null) return true;
        String actual = value.getFingerprintMode() == BffFingerprintMode.DEVICE ? command.getDeviceFingerprint()
                : value.getFingerprintMode() == BffFingerprintMode.IPUA ? FingerprintUtil.compute(command.getClientIp(), command.getUserAgent()) : null;
        return value.getFingerprint().equals(actual);
    }
    private boolean immutable(LoginTransaction before, LoginTransaction after) {
        return Objects.equals(before.getTransactionId(), after.getTransactionId()) && Objects.equals(before.getAppId(), after.getAppId())
                && Objects.equals(before.getBindingId(), after.getBindingId()) && before.getKind() == after.getKind() && before.getDomain() == after.getDomain()
                && Objects.equals(before.getSourceSessionId(), after.getSourceSessionId()) && Objects.equals(before.getSourceSid(), after.getSourceSid())
                && Objects.equals(before.getSourceContextVersion(), after.getSourceContextVersion()) && Objects.equals(before.getSourceRootId(), after.getSourceRootId())
                && Objects.equals(before.getSourceUserId(), after.getSourceUserId()) && Objects.equals(before.getSourceFingerprint(), after.getSourceFingerprint())
                && before.getSourceFingerprintMode() == after.getSourceFingerprintMode() && Objects.equals(before.getResultSessionId(), after.getResultSessionId())
                && before.getSourceGeneration() == after.getSourceGeneration() && before.getSourceBindingEpoch() == after.getSourceBindingEpoch()
                && Objects.equals(before.getTargetTenantId(), after.getTargetTenantId()) && before.getExpiresAt() == after.getExpiresAt();
    }
    private boolean transitionAllowed(BffLoginStage before, BffLoginStage after) {
        return switch (before) {
            case LOGIN, SELECT_TENANT -> after == BffLoginStage.AUTHENTICATING;
            case AUTHENTICATING -> after == BffLoginStage.SELECT_TENANT || after == BffLoginStage.COMMITTING || after == BffLoginStage.UNKNOWN || after == BffLoginStage.FAILED || after == BffLoginStage.EXPIRED;
            case UNKNOWN -> after == BffLoginStage.AUTHENTICATING || after == BffLoginStage.FAILED || after == BffLoginStage.EXPIRED;
            case COMMITTING -> after == BffLoginStage.AUTHENTICATING || after == BffLoginStage.UNKNOWN || after == BffLoginStage.FAILED || after == BffLoginStage.EXPIRED;
            default -> false;
        };
    }
    private List<LedgerEntry> all(JdbcSecurityLedger tx, LedgerTable table, Map<LedgerField, String> filters) {
        var result = new ArrayList<LedgerEntry>(); String cursor = null;
        while (true) { var page = tx.findAfter(table, filters, cursor, QUERY_BATCH, false); result.addAll(page); if (page.size() < QUERY_BATCH) return result; cursor = page.getLast().id(); }
    }
    private BffLedgerResult transactionResult(LoginTransaction value) { var result = new BffLedgerResult(); result.setTransaction(value); result.setAccepted(true); return result; }
    private BffLedgerResult accepted() { var result = new BffLedgerResult(); result.setAccepted(true); return result; }
    private String bindingKey(String appId, String value) { return ledger.digest(BINDING_PURPOSE + appId, value); }
    private String cookieKey(String appId, String value) { return ledger.digest(COOKIE_PURPOSE + appId, value); }
    private boolean valid(String value) { return value != null && OPAQUE.matcher(value).matches(); }
    private String id(BffLedgerCommand command) { String value = command.getId() == null && command.getTransaction() != null ? command.getTransaction().getTransactionId() : command.getId(); if (!valid(value)) throw error(BffErrorCode.INVALID_REQUEST); return value; }
    private boolean terminal(String state) { return BffLoginStage.COMPLETED.getValue().equals(state) || BffLoginStage.FAILED.getValue().equals(state) || BffLoginStage.EXPIRED.getValue().equals(state); }
    private LedgerBffSettings.App app(String id) { if (id == null || id.isBlank()) throw error(BffErrorCode.INVALID_REQUEST); var app = settings.apps().get(id); if (app == null) throw error(BffErrorCode.ENTRY_MISMATCH); return app; }
    private EnumMap<LedgerField, String> fields(LedgerEntry value) { var fields = new EnumMap<LedgerField, String>(LedgerField.class); fields.putAll(value.fields()); return fields; }
    private void replace(JdbcSecurityLedger tx, LedgerTable table, LedgerEntry before, Instant expiry, String payload, Map<LedgerField, String> fields) { if (!tx.compareAndSet(table, before.version(), new LedgerEntry(before.id(), before.version() + 1, expiry, payload, fields))) throw error(BffErrorCode.TRANSACTION_CONFLICT); }
    private Instant earlier(Instant a, Instant b) { return a.isBefore(b) ? a : b; }
    private Instant later(Instant a, Instant b) { return a.isAfter(b) ? a : b; }
    private String random() { byte[] bytes = new byte[BffConstants.TOKEN_BYTES]; RANDOM.nextBytes(bytes); return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    private TenantSessionProof proof(BffSession value) { return new TenantSessionProof(value.getAccessToken(), value.getSid(), value.getUserId(), value.getTenantId(), value.getClientId(), Instant.ofEpochSecond(value.getExpiresAt())); }
    private <T> T require(R<T> value) { if (value == null) throw error(BffErrorCode.AUTH_UNAVAILABLE); if (!value.isSuccess()) throw new BizException(value.getCode(), value.getMessage()); if (value.getData() == null) throw error(BffErrorCode.AUTH_UNAVAILABLE); return value.getData(); }
    private BizException error(BffErrorCode code) { return new BizException(code); }

    /**
     * <p>行锁之外取得的实时成员和并发策略，事务内仍校验来源/代次/截止。</p>
     * @param rule 并发会话策略
     * @param identity 实时成员身份
     * @author jy
     * @since 1.0.0
     */
    private record Preflight(SessionConcurrencyRule rule, OrganizationIdentity identity, LedgerPasswordGrace.Ticket ticket) {
        private Preflight(SessionConcurrencyRule rule, OrganizationIdentity identity) { this(rule, identity, null); }
    }
}
