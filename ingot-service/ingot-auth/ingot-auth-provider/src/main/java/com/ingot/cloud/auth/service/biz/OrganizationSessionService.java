package com.ingot.cloud.auth.service.biz;

import java.time.Instant;
import java.util.Objects;
import java.util.regex.Pattern;
import com.ingot.cloud.auth.api.model.dto.*;
import com.ingot.cloud.auth.api.model.vo.IssuedOrganizationSession;
import com.ingot.cloud.iam.api.model.dto.user.*;
import com.ingot.cloud.iam.api.rpc.RemoteIamOrganizationService;
import com.ingot.framework.commons.constants.BffConstants;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.support.R;
import lombok.RequiredArgsConstructor;
import com.ingot.cloud.auth.ledger.LedgerSwitchIssuance;
import org.springframework.stereotype.Service;

/**
 * <p>编排严格认证、实时成员解析与账本幂等签发，不从Redis恢复身份。</p>
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class OrganizationSessionService {
    private static final Pattern OPAQUE_ID = Pattern.compile(BffConstants.OPAQUE_ID_REGEX);
    private final StrictOrganizationTokenVerifier tokens;
    private final RemoteIamOrganizationService iam;
    private final LedgerSwitchIssuance operations;

    /** 重验 token 与账号安全状态，原组织成员失效不影响账号认证。 */
    public Instant verify(TenantSessionProof proof) {
        var session = tokens.verify(proof);
        require(iam.query(new OrganizationAccountQuery(proof.userId().toString(), proof.tenantId(),
                new OrganizationQuery(1, 1, null))));
        return tokens.deadline(proof, session);
    }

    /** 先严格认证，再返回关系分页；真实空与远端故障保持不同语义。 */
    public OrganizationPage query(TenantOrganizationRequest request) {
        if (request == null) throw new BizException(BffErrorCode.INVALID_REQUEST);
        tokens.verify(request.proof());
        return require(iam.query(new OrganizationAccountQuery(request.proof().userId().toString(),
                request.proof().tenantId(), request.query())));
    }

    /** 创建事务时验证目标资格，任何失败都不产生新会话。 */
    public Instant target(TenantSwitchIssueRequest request) {
        var source = tokens.verify(request.proof());
        if (Objects.equals(request.tenantId(), request.proof().tenantId())) throw new BizException(BffErrorCode.INVALID_REQUEST);
        require(iam.identity(new OrganizationIdentityQuery(source.getUserId().toString(), request.tenantId())));
        return tokens.deadline(request.proof(), source);
    }

    /** 原子预登记操作摘要后仅由首个请求签发；重复请求只能查回同一结果。 */
    public IssuedOrganizationSession issue(String id, TenantSwitchIssueRequest request) {
        validate(id, request);
        return operations.issue(id, request);
    }

    /** 查询本次来源和目标完全相同的原结果，不接受旧操作 ID 绑定新身份。 */
    public IssuedOrganizationSession result(String id, TenantSwitchIssueRequest request) {
        validate(id, request);
        return operations.result(id, request);
    }

    private void validate(String id, TenantSwitchIssueRequest request) {
        if (id == null || !OPAQUE_ID.matcher(id).matches() || request.resultSid() == null
                || !OPAQUE_ID.matcher(request.resultSid()).matches() || request.tenantId() == null
                || Objects.equals(request.tenantId(), request.proof().tenantId())) throw new BizException(BffErrorCode.INVALID_REQUEST);
    }

    private <T> T require(R<T> response) {
        if (response == null) throw new BizException(BffErrorCode.AUTH_UNAVAILABLE);
        if (!response.isSuccess()) throw new BizException(response.getCode(), response.getMessage());
        if (response.getData() == null) throw new BizException(BffErrorCode.AUTH_UNAVAILABLE);
        return response.getData();
    }
}
