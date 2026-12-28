package com.ingot.cloud.iam.interfaces.inner;

import com.ingot.cloud.iam.domain.security.MutationConfirmations;
import com.ingot.cloud.iam.domain.security.SecurityMutationResults;
import com.ingot.framework.commons.model.security.*;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.security.config.annotation.web.configuration.*;
import com.ingot.framework.security.oauth2.server.authorization.SecurityMutationTransport;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * <p>向 Auth 提供已认证的本地结果和保留回执，不接受业务执行或解除阻断指令。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController @Permit(mode = PermitMode.INNER) @RequiredArgsConstructor
public class InnerSecurityMutationAPI {
    private final SecurityMutationTransport transport;
    private final SecurityMutationResults mutations;
    private final MutationConfirmations confirmations;

    /** 签名只授权确认原结果，不创建或重放业务。 */
    @PostMapping(SecurityMutationTransport.CONFIRM_PATH)
    public R<SecurityMutationConfirmation.Receipt> confirm(@Valid @RequestBody SecurityMutationConfirmation proof,
                                                           HttpServletRequest servlet) {
        transport.verifyConfirmation(servlet, proof);
        return R.ok(confirmations.confirm(proof));
    }

    /** 未知操作不返回伪造终态。 */
    @PostMapping(SecurityMutationTransport.RESULT_PATH)
    public R<SecurityMutationResult> result(@Valid @RequestBody SecurityMutationRequest request, HttpServletRequest servlet) {
        transport.verify(servlet, request); return R.ok(mutations.result(request));
    }
    /** 存储或结果不确定时保持503，Auth继续阻断。 */
    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    public org.springframework.http.ResponseEntity<R<Void>> unavailable() {
        return org.springframework.http.ResponseEntity.status(503).body(R.error(com.ingot.framework.commons.constants.SecurityMutationConstants.UNAVAILABLE_CODE, com.ingot.framework.commons.constants.SecurityMutationConstants.UNAVAILABLE_MESSAGE));
    }
}
