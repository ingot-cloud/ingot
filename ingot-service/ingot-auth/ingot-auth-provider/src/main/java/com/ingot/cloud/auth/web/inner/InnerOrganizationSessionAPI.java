package com.ingot.cloud.auth.web.inner;

import java.time.Instant;
import com.ingot.cloud.auth.ledger.AuthorityServiceVerifier;
import com.ingot.cloud.auth.ledger.AuthorityServiceRole;
import jakarta.servlet.http.HttpServletRequest;
import com.ingot.cloud.auth.api.model.dto.*;
import com.ingot.cloud.auth.api.model.vo.IssuedOrganizationSession;
import com.ingot.cloud.auth.api.rpc.RemoteOrganizationSessionService;
import com.ingot.cloud.auth.service.biz.OrganizationSessionService;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.commons.model.support.*;
import com.ingot.framework.feign.exception.InFeignException;
import com.ingot.framework.security.config.annotation.web.configuration.*;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.web.bind.annotation.*;

/**
 * <p>组织切换内部执行面；内部来源标识只控制可达性，账号身份必须另外验证 token。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController
@Permit(mode = PermitMode.INNER)
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class InnerOrganizationSessionAPI implements RShortcuts {
    private final OrganizationSessionService sessions;
    private final AuthorityServiceVerifier services;

    /** 验证当前 token 和实时账号，返回来源认证截止。 */
    @PostMapping(RemoteOrganizationSessionService.VERIFY)
    public R<Instant> verify(@RequestBody TenantSessionProof proof, HttpServletRequest request) { authorize(request, proof); return ok(sessions.verify(proof)); }

    /** 当前 token 通过后才读取组织关系。 */
    @PostMapping(RemoteOrganizationSessionService.QUERY)
    public R<OrganizationPage> query(@RequestBody TenantOrganizationRequest query, HttpServletRequest request) { authorize(request, query); return ok(sessions.query(query)); }

    /** 创建事务前重验目标，但不签发新会话。 */
    @PostMapping(RemoteOrganizationSessionService.TARGET)
    public R<Instant> target(@RequestBody TenantSwitchIssueRequest target, HttpServletRequest request) { authorize(request, target); return ok(sessions.target(target)); }

    /** 同一操作只签发一次，响应仅允许服务端消费。 */
    @PostMapping(RemoteOrganizationSessionService.OPERATION)
    public R<IssuedOrganizationSession> issue(@PathVariable("id") String id, @RequestBody TenantSwitchIssueRequest body, HttpServletRequest request) {
        authorize(request, body); return ok(sessions.issue(id, body));
    }

    /** 只读已有结果；不会以旧来源重做认证签发。 */
    @PostMapping(RemoteOrganizationSessionService.RESULT)
    public R<IssuedOrganizationSession> result(@PathVariable("id") String id, @RequestBody TenantSwitchIssueRequest body, HttpServletRequest request) {
        authorize(request, body); return ok(sessions.result(id, body));
    }

    private void authorize(HttpServletRequest request, Object body) {
        if (services.verify(request, body) != AuthorityServiceRole.BFF) throw new BizException(BffErrorCode.TOKEN_INVALID);
    }

    /** 内部失败保持稳定错误与 HTTP 语义，不能把故障变成零候选。 */
    @ExceptionHandler({BizException.class, InFeignException.class, DataAccessException.class, OAuth2AuthenticationException.class})
    public ResponseEntity<R<?>> failure(RuntimeException exception) {
        var oauth = exception instanceof OAuth2AuthenticationException failure ? failure.getError().getErrorCode() : null;
        String code = exception instanceof BizException error ? error.getCode()
                : exception instanceof InFeignException error ? error.getCode()
                : org.springframework.security.oauth2.core.OAuth2ErrorCodes.INVALID_GRANT.equals(oauth)
                    ? BffErrorCode.CONTEXT_CHANGED.getCode() : BffErrorCode.AUTH_UNAVAILABLE.getCode();
        for (Throwable cause = exception; cause != null; cause = cause.getCause())
            if (cause instanceof DataAccessException) { code = BffErrorCode.AUTH_UNAVAILABLE.getCode(); break; }
        if (log.isDebugEnabled()) {
            var location = java.util.Arrays.stream(exception.getStackTrace())
                    .filter(frame -> frame.getClassName().startsWith(com.ingot.cloud.auth.ledger.LedgerSwitchIssuance.class.getPackageName()))
                    .limit(4).toList();
            log.debug("[SecurityLedger] organization operation rejected, code={}, type={}, oauthCode={}, location={}",
                    code, exception.getClass().getSimpleName(), oauth, location);
        }
        var bff = BffErrorCode.find(code);
        var iam = IamReasonCode.find(code);
        int status = bff != null ? bff.getHttpStatus() : iam != null ? iam.getHttpStatus() : BffErrorCode.AUTH_UNAVAILABLE.getHttpStatus();
        String message = bff != null ? bff.getText() : iam != null ? iam.getText() : BffErrorCode.AUTH_UNAVAILABLE.getText();
        return ResponseEntity.status(status).body(R.error(code, message));
    }
    /** 请求体/校验错误属于400，不能伪装成存储不可用。 */
    @ExceptionHandler({org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.bind.MethodArgumentNotValidException.class, jakarta.validation.ConstraintViolationException.class})
    public org.springframework.http.ResponseEntity<com.ingot.framework.commons.model.support.R<Void>> invalidRequest() {
        var error = com.ingot.framework.commons.model.bff.BffErrorCode.INVALID_REQUEST;
        return org.springframework.http.ResponseEntity.badRequest().body(com.ingot.framework.commons.model.support.R.error(error.getCode(), error.getText()));
    }

}
