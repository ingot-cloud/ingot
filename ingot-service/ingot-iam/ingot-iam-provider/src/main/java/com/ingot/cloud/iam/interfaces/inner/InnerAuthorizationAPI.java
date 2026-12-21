package com.ingot.cloud.iam.interfaces.inner;

import com.ingot.cloud.iam.api.model.dto.authorization.AuthorizationSnapshotDTO;
import com.ingot.cloud.iam.api.model.dto.authorization.AuthorizationSnapshotRequest;
import com.ingot.cloud.iam.application.authorization.snapshot.LocalAuthorizationSnapshotLoader;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.commons.model.support.RShortcuts;
import com.ingot.framework.security.config.annotation.web.configuration.Permit;
import com.ingot.framework.security.config.annotation.web.configuration.PermitMode;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * <p>内部授权快照只使用认证传递的成员上下文，并从新模型求值精确 ACTION。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Permit(mode = PermitMode.INNER)
@RestController
@RequestMapping("/inner/authorization")
@RequiredArgsConstructor
public class InnerAuthorizationAPI implements RShortcuts {
    private final LocalAuthorizationSnapshotLoader snapshots;

    /**
     * 返回当前认证用户的授权快照。
     *
     * @param request 可选身份；与上下文不一致时 403
     * @return 快照
     */
    @PostMapping("/snapshot")
    public R<AuthorizationSnapshotDTO> snapshot(@RequestBody(required = false) AuthorizationSnapshotRequest request) {
        try {
            return ok(snapshots.assemble(
                    request == null ? null : request.getTenantId(),
                    request == null ? null : request.getUserId()));
        } catch (BizException failure) {
            // 只有完成服务认证并进入 IAM 求值后，才能把明确的身份失效作为 RPC 业务结果。
            // HTTP 401 还可能是服务调用认证失败，部分客户端不会交付其正文。
            if (IamReasonCode.IDENTITY_INVALID.getCode().equals(failure.getCode()))
                return R.error(IamReasonCode.IDENTITY_INVALID);
            throw failure;
        }
    }
}
