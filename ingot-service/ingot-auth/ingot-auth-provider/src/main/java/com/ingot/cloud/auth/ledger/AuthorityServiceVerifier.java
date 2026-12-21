package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.BffErrorCode;
import com.ingot.framework.commons.utils.SessionAuthoritySignature;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;

/**
 * <p>精确绑定HTTP方法、路径、时间及已知DTO，Inside头不能代替服务认证。</p>
 * @author jy
 * @since 1.0.0
 */
@RequiredArgsConstructor
public final class AuthorityServiceVerifier {
    private final AuthorityServiceProperties properties;

    public void requireFileEntry() {
        var callers = properties.getCallers();
        String key = com.ingot.framework.commons.model.bff.FileSession.CALLER;
        var caller = callers.get(key);
        if (caller == null || caller.role() != AuthorityServiceRole.FILE_ENTRY)
            throw new IllegalStateException("Missing file entry role");
        SessionAuthoritySignature.validate(caller.secret());
        if (callers.entrySet().stream().anyMatch(entry -> !key.equals(entry.getKey())
                && caller.secret().equals(entry.getValue().secret())))
            throw new IllegalStateException("Reused file entry key");
    }

    /** 校验服务签名；用户凭据仍由执行器逐请求验证。 */
    public AuthorityServiceRole verify(HttpServletRequest request, Object body) {
        String id = request.getHeader(SessionAuthorityConstants.KEY_ID_HEADER);
        String signedAt = request.getHeader(SessionAuthorityConstants.SIGNED_AT_HEADER);
        var caller = id == null ? null : properties.getCallers().get(id);
        if (caller == null || caller.role() == null || signedAt == null) throw denied();
        try {
            Instant at = Instant.parse(signedAt), now = Instant.now();
            if (at.isBefore(now.minusSeconds(SessionAuthorityConstants.SIGNATURE_WINDOW_SECONDS))
                    || at.isAfter(now.plusSeconds(SessionAuthorityConstants.SIGNATURE_WINDOW_SECONDS))) throw denied();
            if (!SessionAuthoritySignature.verify(caller.secret(), id, signedAt, request.getMethod(), request.getRequestURI(), body,
                    request.getHeader(SessionAuthorityConstants.SIGNATURE_HEADER))) throw denied();
        } catch (IllegalArgumentException exception) { throw denied(); }
        return caller.role();
    }
    private BizException denied() { return new BizException(BffErrorCode.TOKEN_INVALID); }
}
