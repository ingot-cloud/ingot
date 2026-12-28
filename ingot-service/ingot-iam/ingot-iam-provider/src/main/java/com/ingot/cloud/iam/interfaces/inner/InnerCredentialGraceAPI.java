package com.ingot.cloud.iam.interfaces.inner;

import com.ingot.cloud.iam.domain.security.CredentialReservations;
import com.ingot.framework.commons.model.security.*;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.security.config.annotation.web.configuration.*;
import com.ingot.framework.security.oauth2.server.authorization.SecurityMutationTransport;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * <p>仅由 Auth 签名调用，预占和确认分别验签。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController @Permit(mode = PermitMode.INNER) @RequiredArgsConstructor
public class InnerCredentialGraceAPI {
    private final SecurityMutationTransport transport;
    private final CredentialReservations reservations;

    @PostMapping(SecurityMutationTransport.RESERVE_PATH)
    public R<CredentialGrace.Reply> reserve(@Valid @RequestBody CredentialGrace.Request request, HttpServletRequest servlet) {
        transport.verifyGrace(servlet, request);
        return R.ok(reservations.reserve(request));
    }

    @PostMapping(SecurityMutationTransport.RESOLVE_PATH)
    public R<CredentialGrace.Reply> resolve(@Valid @RequestBody CredentialGrace.Resolution outcome, HttpServletRequest servlet) {
        transport.verifyGrace(servlet, outcome);
        return R.ok(reservations.resolve(outcome));
    }

    /** 存储或结果不确定时保持503，Auth继续阻断。 */
    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    public org.springframework.http.ResponseEntity<R<Void>> unavailable() {
        return org.springframework.http.ResponseEntity.status(503).body(R.error(com.ingot.framework.commons.constants.SecurityMutationConstants.UNAVAILABLE_CODE, com.ingot.framework.commons.constants.SecurityMutationConstants.UNAVAILABLE_MESSAGE));
    }
}
