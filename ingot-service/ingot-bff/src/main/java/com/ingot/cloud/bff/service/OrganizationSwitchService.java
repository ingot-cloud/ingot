package com.ingot.cloud.bff.service;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import com.ingot.cloud.auth.api.model.dto.*;
import com.ingot.cloud.auth.api.rpc.RemoteOrganizationSessionService;
import com.ingot.cloud.bff.config.BffAppRegistry;
import com.ingot.cloud.bff.config.BffProperties;
import com.ingot.cloud.bff.error.BffAuthException;
import com.ingot.framework.commons.model.bff.AuthBinding;
import com.ingot.framework.commons.model.bff.LoginTransaction;
import com.ingot.cloud.bff.model.dto.*;
import com.ingot.framework.commons.constants.*;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.feign.exception.InFeignException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * <p>用当前 token 证明发起独立组织切换，来源代次 CAS 成功后才投递新 Cookie。</p>
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class OrganizationSwitchService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String TENANT_ID_PATTERN = "[1-9][0-9]{0,18}";
    private final BffAppRegistry registry;
    private final BffProperties properties;
    private final BffSessionService sessions;
    private final LoginTransactionService store;
    private final RemoteOrganizationSessionService auth;
    private final OrganizationSwitchAudit audit;

    /** 校验当前绑定和 token 后读取其他有效组织，零候选不创建事务。 */
    public OrganizationPage query(OrganizationQuery query, HttpServletRequest request) {
        var app = app(request);
        var source = current(request, app);
        return remote(() -> auth.query(new TenantOrganizationRequest(proof(source), query)), false);
    }

    /** 固定来源和目标；Auth 只验证资格，不提前签发 token。 */
    public OrganizationSwitchView create(OrganizationSwitchRequest input, HttpServletRequest request) {
        var app = app(request);
        var source = current(request, app);
        if (input == null || input.tenantId() == null || !input.tenantId().matches(TENANT_ID_PATTERN))
            throw new BffAuthException(BffErrorCode.INVALID_REQUEST);
        String resultSid = UUID.randomUUID().toString();
        Instant deadline = remote(() -> auth.target(new TenantSwitchIssueRequest(proof(source), input.tenantId(), resultSid)), false);
        var tx = new LoginTransaction();
        tx.setKind(BffTransactionKind.ORGANIZATION_SWITCH);
        tx.setTransactionId(random());
        tx.setAppId(app.getAppId());
        tx.setDomain(app.getDomain());
        tx.setBindingId(source.getBindingId());
        tx.setSourceSessionId(source.getSessionId());
        tx.setSourceSid(source.getSid());
        tx.setSourceContextVersion(source.getTransactionId());
        tx.setSourceFingerprint(source.getFingerprint());
        tx.setSourceFingerprintMode(source.getFingerprintMode());
        tx.setSourceUserId(source.getUserId());
        tx.setTargetTenantId(input.tenantId());
        tx.setIssuedSid(resultSid);
        tx.setResultSessionId(random());
        tx.setStage(BffLoginStage.LOGIN);
        tx.setExpiresAt(Math.min(store.now() + properties.getTransactionTtl(), deadline.getEpochSecond()));
        tx.setAuthenticationExpiresAt(deadline.getEpochSecond());
        store.create(tx);
        return view(tx, request);
    }

    /** 同一事务只调用一次签发；后续提交只查询原结果，成功替换仍受来源代次 CAS 保护。 */
    public OrganizationSwitchView commit(String id, HttpServletRequest request, HttpServletResponse response) {
        var app = app(request);
        var tx = transaction(id, request, app, true);
        if (tx.getStage() == BffLoginStage.COMPLETED) return view(tx, request);
        var source = requireSource(tx, request, app);
        remote(() -> auth.verify(proof(source)), false);
        boolean issue = tx.getStage() == BffLoginStage.LOGIN;
        if (issue) store.claim(tx, BffLoginStage.LOGIN); else store.claimResult(tx);
        var result = resultSession(tx, source);
        if (issue) store.registerIssuance(tx, result);
        var input = new TenantSwitchIssueRequest(proof(source), tx.getTargetTenantId(), tx.getIssuedSid());
        try {
            var issued = remote(() -> issue ? auth.issue(id, input) : auth.result(id, input), true);
            if (issued == null) {
                store.transition(tx, BffLoginStage.UNKNOWN, null);
                return view(tx, request);
            }
            if (!Objects.equals(issued.sid(), tx.getIssuedSid()) || issued.expiresAt() == null)
                throw new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE);
            result.setAccessToken(issued.accessToken());
            result.setRefreshToken(issued.refreshToken());
            result.setExpiresAt(Math.min(result.getExpiresAt(), issued.expiresAt().getEpochSecond()));
            result.setRecoveryExpiresAt(Math.min(result.getExpiresAt(), store.now() + properties.getCompletionRecoveryTtl()));
            sessions.bindIdentity(result, app);
            if (!Objects.equals(result.getUserId(), tx.getSourceUserId())) throw new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE);
            store.transition(tx, BffLoginStage.COMMITTING, result);
            store.commit(tx, result, source.getSessionId());
            audit.record(tx, source.getTenantId(), true, null);
            sessions.writeSession(result, response);
            sessions.writeBinding(app.getAppId(), tx.getBindingId(), store.bindingTtl(app.getAppId(), tx.getBindingId()), response);
            return view(tx, request);
        } catch (RuntimeException exception) {
            // 以Auth账本中的状态为准，commit 回包丢失不能误撤已提交的新身份。
            try {
                var actual = store.require(app.getAppId(), id, tx.getBindingId());
                // 后台已完成同一意图时仅恢复其当前有效结果；不能再次签发或沿用已退休来源。
                if (actual.getStage() == BffLoginStage.COMPLETED) return resume(id, request, response);
                boolean owns = actual.getVersion() == tx.getVersion()
                        || (tx.getStage() == BffLoginStage.COMPLETED && actual.getStage() == BffLoginStage.COMMITTING
                            && actual.getVersion() + 1 == tx.getVersion());
                if (actual.getStage() != BffLoginStage.COMPLETED && owns) {
                    boolean definitive = exception instanceof BffAuthException failure
                            && failure.getErrorCode() != BffErrorCode.AUTH_UNAVAILABLE
                            && failure.getErrorCode() != BffErrorCode.TRANSACTION_BUSY;
                    store.transition(actual, definitive ? BffLoginStage.FAILED : BffLoginStage.UNKNOWN, null);
                    if (definitive) audit.record(actual, source.getTenantId(), false,
                            ((BffAuthException) exception).getErrorCode().getCode());
                }
            } catch (RuntimeException ignored) { /* 已持久登记的 sid 由可靠队列回收。 */ }
            throw exception;
        }
    }

    /** 只读原绑定的事务，不查询或再次执行 Auth 签发。 */
    public OrganizationSwitchView read(String id, HttpServletRequest request) {
        return view(transaction(id, request, app(request), false), request);
    }

    /** 经严格恢复命令复验凭据代次与账号安全后，只补发当前同一结果的Cookie。 */
    public OrganizationSwitchView resume(String id, HttpServletRequest request, HttpServletResponse response) {
        var app = app(request);
        var tx = transaction(id, request, app, true);
        if (tx.getStage() != BffLoginStage.COMPLETED) throw new BffAuthException(BffErrorCode.RESULT_UNAVAILABLE);
        var result = store.recoverSession(tx);
        if (result == null || !Objects.equals(result.getBindingId(), tx.getBindingId())
                || !sessions.verifyFingerprint(result, request)) throw new BffAuthException(BffErrorCode.RESULT_UNAVAILABLE);
        sessions.writeSession(result, response);
        return view(tx, request);
    }

    private BffAppRegistration app(HttpServletRequest request) {
        var app = registry.requireFromRequest(request);
        registry.requireEntry(BffConstants.ENTRY_TENANT, app);
        return app;
    }
    private AuthBinding binding(HttpServletRequest request, BffAppRegistration app, boolean csrf) {
        var binding = store.findBinding(app.getAppId(), sessions.bindingId(request, app));
        if (binding == null) throw new BffAuthException(BffErrorCode.BINDING_MISMATCH);
        if (csrf && !Objects.equals(binding.getCsrfToken(), request.getHeader(BffConstants.CSRF_HEADER)))
            throw new BffAuthException(BffErrorCode.CSRF_INVALID);
        return binding;
    }
    private BffSession current(HttpServletRequest request, BffAppRegistration app) {
        var binding = binding(request, app, true);
        var source = sessions.getSession(request, true);
        if (source == null) throw new BffAuthException(BffErrorCode.TOKEN_INVALID);
        if (!Objects.equals(binding.getBindingId(), source.getBindingId())) throw new BffAuthException(BffErrorCode.BINDING_MISMATCH);
        if (source.getTransactionId() == null || !Objects.equals(source.getTransactionId(), request.getHeader(HeaderConstants.BFF_CONTEXT_VERSION)))
            throw new BffAuthException(BffErrorCode.CONTEXT_CHANGED);
        return source;
    }
    private LoginTransaction transaction(String id, HttpServletRequest request, BffAppRegistration app, boolean csrf) {
        var tx = store.require(app.getAppId(), id, binding(request, app, csrf).getBindingId());
        if (tx.getKind() != BffTransactionKind.ORGANIZATION_SWITCH) throw new BffAuthException(BffErrorCode.INVALID_REQUEST);
        var original = new BffSession();
        original.setFingerprint(tx.getSourceFingerprint());
        original.setFingerprintMode(tx.getSourceFingerprintMode());
        if (!sessions.verifyFingerprint(original, request)) throw new BffAuthException(BffErrorCode.BINDING_MISMATCH);
        return tx;
    }
    private BffSession requireSource(LoginTransaction tx, HttpServletRequest request, BffAppRegistration app) {
        var source = current(request, app);
        if (!Objects.equals(tx.getSourceSessionId(), source.getSessionId()) || !Objects.equals(tx.getSourceSid(), source.getSid())
                || !Objects.equals(tx.getSourceContextVersion(), source.getTransactionId())
                || !Objects.equals(tx.getSourceUserId(), source.getUserId())) throw new BffAuthException(BffErrorCode.CONTEXT_CHANGED);
        return source;
    }
    private TenantSessionProof proof(BffSession session) {
        return new TenantSessionProof(session.getAccessToken(), session.getSid(), session.getUserId(), session.getTenantId(),
                session.getClientId(), Instant.ofEpochSecond(session.getExpiresAt()));
    }
    private BffSession resultSession(LoginTransaction tx, BffSession source) {
        var result = new BffSession();
        result.setAppId(tx.getAppId());
        result.setDomain(tx.getDomain().getValue());
        result.setSessionId(tx.getResultSessionId());
        result.setSid(tx.getIssuedSid());
        result.setTransactionId(tx.getTransactionId());
        result.setBindingId(tx.getBindingId());
        result.setUserId(tx.getSourceUserId());
        result.setClientId(source.getClientId());
        result.setTenantId(tx.getTargetTenantId());
        result.setCreatedAt(store.now());
        result.setExpiresAt(tx.getAuthenticationExpiresAt());
        result.setRecoveryExpiresAt(Math.min(result.getExpiresAt(), store.now() + properties.getCompletionRecoveryTtl()));
        result.setFingerprint(source.getFingerprint());
        result.setFingerprintMode(source.getFingerprintMode());
        return result;
    }
    private OrganizationSwitchView view(LoginTransaction tx, HttpServletRequest request) {
        boolean completed = tx.getStage() == BffLoginStage.COMPLETED;
        Boolean established = null;
        if (completed) {
            var actual = sessions.getSession(request, false);
            established = actual != null && Objects.equals(tx.getResultSessionId(), actual.getSessionId());
        }
        BffSwitchStage stage = switch (tx.getStage()) {
            case LOGIN -> BffSwitchStage.PREPARED;
            case AUTHENTICATING -> BffSwitchStage.ISSUING;
            case COMMITTING -> BffSwitchStage.COMMITTING;
            case COMPLETED -> BffSwitchStage.COMPLETED;
            case FAILED -> BffSwitchStage.FAILED;
            case EXPIRED -> BffSwitchStage.EXPIRED;
            default -> BffSwitchStage.UNKNOWN;
        };
        return new OrganizationSwitchView(tx.getTransactionId(), tx.getTargetTenantId(), stage,
                Instant.ofEpochSecond(store.deadline(tx)), completed ? Instant.ofEpochSecond(tx.getRecoveryExpiresAt()) : null, established);
    }
    private <T> T remote(Supplier<R<T>> operation, boolean nullable) {
        try {
            var result = operation.get();
            if (result == null) throw new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE);
            if (!result.isSuccess()) throw error(result.getCode());
            if (!nullable && result.getData() == null) throw new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE);
            return result.getData();
        } catch (InFeignException exception) { throw error(exception.getCode()); }
    }
    private BffAuthException error(String code) {
        var bff = BffErrorCode.find(code);
        if (bff != null) return new BffAuthException(bff);
        var iam = IamReasonCode.find(code);
        return new BffAuthException(iam == IamReasonCode.IDENTITY_INVALID ? BffErrorCode.TOKEN_INVALID
                : iam == IamReasonCode.PASSWORD_CHANGE_REQUIRED ? BffErrorCode.PASSWORD_CHANGE_REQUIRED
                : iam == IamReasonCode.AUTHORIZATION_UNAVAILABLE || iam == null ? BffErrorCode.AUTH_UNAVAILABLE
                : BffErrorCode.IDENTITY_UNAVAILABLE);
    }
    private String random() {
        byte[] bytes = new byte[BffConstants.TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
