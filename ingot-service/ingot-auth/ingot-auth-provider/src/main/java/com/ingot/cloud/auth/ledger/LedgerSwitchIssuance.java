package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.auth.api.model.dto.TenantSwitchIssueRequest;
import com.ingot.cloud.auth.api.model.vo.IssuedOrganizationSession;
import com.ingot.cloud.auth.service.biz.OrganizationTokenIssuer;
import com.ingot.cloud.auth.service.biz.StrictOrganizationTokenVerifier;
import com.ingot.cloud.iam.api.model.dto.user.OrganizationIdentityQuery;
import com.ingot.cloud.iam.api.rpc.RemoteIamOrganizationService;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.BffErrorCode;
import com.ingot.framework.commons.model.bff.BffLoginStage;
import com.ingot.framework.commons.model.support.R;
import lombok.RequiredArgsConstructor;

/**
 * <p>固定来源的持久签发操作：先登记并领取租约，凭据候选与结果登记由同一事务完成。</p>
 * @author jy
 * @since 1.0.0
 */
@RequiredArgsConstructor
public final class LedgerSwitchIssuance {
    private static final long LEASE_SECONDS = 30;
    private static final long TRANSACTION_SECONDS = 600;
    private static final String DIGEST_PURPOSE = "organization-switch-request";
    private final JdbcSecurityLedger ledger;
    private final LedgerAuthorizations authorizations;
    private final StrictOrganizationTokenVerifier tokens;
    private final RemoteIamOrganizationService iam;
    private final OrganizationTokenIssuer issuer;
    private final LedgerOperationCodec codec = new LedgerOperationCodec();
    private final ObjectMapper mapper = new ObjectMapper();

    /** 仅内部非BFF调用者预登记；BFF操作由绑定事务端口登记，不允许issue创建未知操作。 */
    public String prepare(TenantSwitchIssueRequest request) {
        tokens.verify(request.proof());
        var target = require(iam.identity(new OrganizationIdentityQuery(request.proof().userId().toString(), request.tenantId())));
        if (target == null || Objects.equals(request.tenantId(), request.proof().tenantId())) throw error(BffErrorCode.INVALID_REQUEST);
        return ledger.transaction(tx -> {
            var source = tx.read(LedgerTable.SESSION, request.proof().sid(), false).orElseThrow(() -> error(BffErrorCode.TOKEN_INVALID));
            String root = source.fields().get(LedgerField.ROOT_ID);
            var data = new LedgerOperationData(); data.setSourceRootId(root);
            data.setSourceGeneration(Long.parseLong(source.fields().get(LedgerField.GENERATION))); data.setSwitchRequest(request);
            String id = randomId();
            Instant deadline = earlier(request.proof().notAfter(), tx.now().plusSeconds(TRANSACTION_SECONDS));
            if (!tx.insert(LedgerTable.OPERATION, new LedgerEntry(id, 0, deadline, codec.encode(data),
                    Map.of(LedgerField.ROOT_ID, root, LedgerField.CLIENT_ID, request.proof().clientId(),
                            LedgerField.REQUEST_DIGEST, digest(request), LedgerField.RESULT_SID, request.resultSid(),
                            LedgerField.GENERATION, Long.toString(data.getSourceGeneration()), LedgerField.LEASE_FENCE, "0",
                            LedgerField.STATUS, BffLoginStage.LOGIN.getValue())))) throw error(BffErrorCode.TRANSACTION_CONFLICT);
            return id;
        });
    }

    /** 重复调用只读取已经登记的同一字节结果；失去租约的签名计算不能生效。 */
    public IssuedOrganizationSession issue(String id, TenantSwitchIssueRequest request) {
        var source = tokens.verify(request.proof());
        var target = require(iam.identity(new OrganizationIdentityQuery(source.getUserId().toString(), request.tenantId())));
        Instant deadline = tokens.deadline(request.proof(), source);
        Claim claim = ledger.transaction(tx -> {
            var operation = operation(tx, id, request, true);
            var data = codec.decode(operation.payload());
            if (data.getIssued() != null) return new Claim(data.getIssued(), 0, data.getSourceRootId(), data.getSourceGeneration());
            Instant leaseUntil = operation.fields().containsKey(LedgerField.LEASE_UNTIL)
                    ? Instant.parse(operation.fields().get(LedgerField.LEASE_UNTIL)) : null;
            if (leaseUntil != null && leaseUntil.isAfter(tx.now())) throw error(BffErrorCode.TRANSACTION_BUSY);
            long fence = Math.addExact(Long.parseLong(operation.fields().get(LedgerField.LEASE_FENCE)), 1);
            var fields = fields(operation); fields.put(LedgerField.LEASE_FENCE, Long.toString(fence));
            fields.put(LedgerField.LEASE_UNTIL, earlier(operation.expiresAt(), tx.now().plusSeconds(LEASE_SECONDS)).toString());
            fields.put(LedgerField.STATUS, BffLoginStage.AUTHENTICATING.getValue());
            if (!tx.compareAndSet(LedgerTable.OPERATION, operation.version(), new LedgerEntry(operation.id(), operation.version() + 1,
                    operation.expiresAt(), operation.payload(), fields))) throw error(BffErrorCode.TRANSACTION_CONFLICT);
            return new Claim(null, fence, data.getSourceRootId(), data.getSourceGeneration());
        });
        if (claim.existing() != null) return claim.existing();
        // 签名在行锁之外；授权save会在一个事务中核对fence并保存候选+结果。
        issuer.issueCandidate(id, claim.fence(), claim.rootId(), claim.sourceGeneration() + 1, request, source, target, deadline);
        return result(id, request);
    }

    /** 尚未激活时查询原候选；完成后的浏览器恢复改走绑定/结果代次证明。 */
    public IssuedOrganizationSession result(String id, TenantSwitchIssueRequest request) {
        tokens.verify(request.proof());
        return ledger.transaction(tx -> codec.decode(operation(tx, id, request, false).payload()).getIssued());
    }

    /** BFF创建与Auth执行共用同一不可变业务摘要，不包含会正常轮换的AT字节。 */
    public String digest(TenantSwitchIssueRequest request) {
        try {
            return ledger.digest(DIGEST_PURPOSE, mapper.writeValueAsString(List.of(request.proof().sid(),
                    request.proof().userId().toString(), request.proof().tenantId(), request.proof().clientId(),
                    request.proof().notAfter().toString(), request.tenantId(), request.resultSid())));
        } catch (JsonProcessingException exception) { throw error(BffErrorCode.INVALID_REQUEST); }
    }

    private LedgerEntry operation(JdbcSecurityLedger tx, String id, TenantSwitchIssueRequest request, boolean lock) {
        LedgerEntry row = tx.read(LedgerTable.OPERATION, id, lock).orElseThrow(() -> error(BffErrorCode.TRANSACTION_EXPIRED));
        if (!row.expiresAt().isAfter(tx.now())) throw error(BffErrorCode.TRANSACTION_EXPIRED);
        if (!digest(request).equals(row.fields().get(LedgerField.REQUEST_DIGEST))
                || !request.resultSid().equals(row.fields().get(LedgerField.RESULT_SID))) throw error(BffErrorCode.TRANSACTION_CONFLICT);
        String state = row.fields().get(LedgerField.STATUS);
        if (BffLoginStage.FAILED.getValue().equals(state) || BffLoginStage.EXPIRED.getValue().equals(state)
                || BffLoginStage.COMPLETED.getValue().equals(state)) throw error(BffErrorCode.TRANSACTION_CONFLICT);
        var data = codec.decode(row.payload());
        var root = tx.read(LedgerTable.CONTEXT, data.getSourceRootId(), false).orElseThrow(() -> error(BffErrorCode.TOKEN_INVALID));
        if (!LedgerLifecycle.ACTIVE.getValue().equals(root.fields().get(LedgerField.STATUS))
                || !Long.toString(data.getSourceGeneration()).equals(root.fields().get(LedgerField.GENERATION))
                || !request.proof().sid().equals(root.fields().get(LedgerField.CURRENT_SID))) throw error(BffErrorCode.CONTEXT_CHANGED);
        return row;
    }
    private <T> T require(R<T> response) {
        if (response == null) throw error(BffErrorCode.AUTH_UNAVAILABLE);
        if (!response.isSuccess()) throw new BizException(response.getCode(), response.getMessage());
        if (response.getData() == null) throw error(BffErrorCode.AUTH_UNAVAILABLE);
        return response.getData();
    }
    private EnumMap<LedgerField, String> fields(LedgerEntry row) { var fields = new EnumMap<LedgerField, String>(LedgerField.class); fields.putAll(row.fields()); return fields; }
    private Instant earlier(Instant a, Instant b) { return a.isBefore(b) ? a : b; }
    private String randomId() { byte[] value = new byte[32]; new java.security.SecureRandom().nextBytes(value); return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(value); }
    private BizException error(BffErrorCode code) { return new BizException(code); }

    /**
     * <p>签名工作者持有的不可变租约证明，凭据不进入日志。</p>
     * @param existing 已登记结果
     * @param fence 本次执行栅栏
     * @param rootId 来源上下文
     * @param sourceGeneration 来源组织代次
     * @author jy
     * @since 1.0.0
     */
    private record Claim(IssuedOrganizationSession existing, long fence, String rootId, long sourceGeneration) {
        @Override public String toString() { return "LedgerIssuanceClaim[redacted]"; }
    }
}
