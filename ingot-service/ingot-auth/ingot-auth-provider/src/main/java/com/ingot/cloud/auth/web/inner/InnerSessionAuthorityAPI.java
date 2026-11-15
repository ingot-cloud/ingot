package com.ingot.cloud.auth.web.inner;

import java.util.Objects;
import com.ingot.cloud.auth.config.OrganizationJwtDecoder;
import com.ingot.cloud.auth.ledger.*;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.security.config.annotation.web.configuration.*;
import com.ingot.framework.security.oauth2.jwt.JwtClaimNamesExtension;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.bind.annotation.*;

/**
 * <p>服务签名保护的身份权威端点，用户token与会话代次仍分别实时校验。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController
@Permit(mode = PermitMode.INNER)
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class InnerSessionAuthorityAPI {
    private static final String ACTION_ATTRIBUTE = InnerSessionAuthorityAPI.class.getName() + ".action";
    private final AuthorityServiceVerifier services;
    private final LedgerBffTransactions bff;
    private final LedgerAuthorizations authorizations;
    private final OrganizationJwtDecoder decoder;
    private final JdbcSecurityLedger ledger;

    /** Gateway只能验证实际Cookie，不能创建、替换或注销BFF身份。 */
    @PostMapping(SessionAuthorityConstants.BFF_COMMAND)
    public R<BffLedgerResult> execute(@jakarta.validation.Valid @RequestBody BffLedgerCommand command, HttpServletRequest request) {
        var role = services.verify(request, command);
        request.setAttribute(ACTION_ATTRIBUTE, command.getAction());
        if (role != AuthorityServiceRole.BFF && !(role == AuthorityServiceRole.GATEWAY && command.getAction() == BffLedgerAction.READ_SESSION))
            throw new BizException(BffErrorCode.TOKEN_INVALID);
        return R.ok(bff.execute(command));
    }

    /** 只返回已提交且当前有效的实际AT身份；不返回任何凭据。 */
    @PostMapping(SessionAuthorityConstants.RESOLVE_ACCESS)
    public R<AuthorityIdentity> access(@RequestBody AuthorityAccessProof proof, HttpServletRequest request) {
        services.verify(request, proof);
        if (proof == null || proof.accessToken() == null || proof.sid() == null) throw new BizException(BffErrorCode.TOKEN_INVALID);
        return ledger.transaction(tx -> resolve(proof));
    }

    private R<AuthorityIdentity> resolve(AuthorityAccessProof proof) {
        var jwt = decoder.decode(proof.accessToken());
        if (!Objects.equals(proof.sid(), JwtClaimNamesExtension.getSid(jwt))) throw new BizException(BffErrorCode.TOKEN_INVALID);
        var actual = authorizations.resolveAccessToken(proof.accessToken(), proof.sid()).orElse(null);
        if (actual != null && (!Objects.equals(actual.getUserId(), JwtClaimNamesExtension.getId(jwt))
                || !Objects.equals(actual.getTenantId(), JwtClaimNamesExtension.getTenantId(jwt))
                || jwt.getAudience().size() != 1 || !jwt.getAudience().contains(actual.getClientId()))) throw new BizException(BffErrorCode.TOKEN_INVALID);
        return R.ok(actual == null ? null : new AuthorityIdentity(actual.getSid(), actual.getUserId(), actual.getTenantId(), actual.getClientId(),
                actual.getPrincipalName(), actual.getAuthType(), actual.getUserType(), actual.getAuthorizationContext(), actual.getAuthorities(), actual.getDeptIds(), actual.getIssuedAt(), actual.getExpiresAt()));
    }

    /** 存储或依赖不确定时503，绝不以401/空会话掩盖故障。 */
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<R<?>> failure(RuntimeException exception, HttpServletRequest request) {
        BffErrorCode code = exception instanceof BizException business ? BffErrorCode.find(business.getCode())
                : exception instanceof JwtException ? BffErrorCode.TOKEN_INVALID : BffErrorCode.AUTH_UNAVAILABLE;
        for (Throwable cause = exception; cause != null; cause = cause.getCause())
            if (cause instanceof org.springframework.dao.DataAccessException) { code = BffErrorCode.AUTH_UNAVAILABLE; break; }
        if (code == null) code = BffErrorCode.AUTH_UNAVAILABLE;
        if (code == BffErrorCode.AUTH_UNAVAILABLE) {
            Throwable root = exception;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            String oauthCode = exception instanceof org.springframework.security.oauth2.core.OAuth2AuthenticationException oauth
                    ? oauth.getError().getErrorCode() : null;
            var location = java.util.Arrays.stream(root.getStackTrace())
                    .filter(frame -> frame.getClassName().startsWith(LedgerBffTransactions.class.getPackageName()))
                    .limit(4).toList();
            log.warn("[SecurityLedger] authority request unavailable, action={}, type={}, cause={}, oauthCode={}, location={}",
                    request.getAttribute(ACTION_ATTRIBUTE), exception.getClass().getSimpleName(), root.getClass().getSimpleName(), oauthCode, location);
        }
        if (log.isDebugEnabled()) {
            var location = java.util.Arrays.stream(exception.getStackTrace())
                    .filter(frame -> frame.getClassName().startsWith(LedgerBffTransactions.class.getPackageName()))
                    .limit(4).toList();
            log.debug("[SecurityLedger] authority rejection, action={}, code={}, location={}",
                    request.getAttribute(ACTION_ATTRIBUTE), code.getCode(), location);
        }
        return ResponseEntity.status(code.getHttpStatus()).body(R.error(code.getCode(), code.getText()));
    }
    /** 请求体/校验错误属于400，不能伪装成存储不可用。 */
    @ExceptionHandler({org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.bind.MethodArgumentNotValidException.class, jakarta.validation.ConstraintViolationException.class})
    public org.springframework.http.ResponseEntity<com.ingot.framework.commons.model.support.R<Void>> invalidRequest() {
        var error = com.ingot.framework.commons.model.bff.BffErrorCode.INVALID_REQUEST;
        return org.springframework.http.ResponseEntity.badRequest().body(com.ingot.framework.commons.model.support.R.error(error.getCode(), error.getText()));
    }

}
