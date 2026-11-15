package com.ingot.cloud.auth.web.inner;

import com.ingot.cloud.auth.ledger.LedgerMutationFences;
import com.ingot.framework.commons.model.security.SecurityMutationRequest;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.security.config.annotation.web.configuration.*;
import com.ingot.framework.security.oauth2.server.authorization.SecurityMutationTransport;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * <p>仅IAM安全变更服务可持久阻断账号；操作ID或Inside头不能代替服务认证。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController @Permit(mode = PermitMode.INNER) @RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class InnerSecurityMutationAPI {
    private final SecurityMutationTransport transport;
    private final LedgerMutationFences mutations;
    /** 只在Auth事务确定提交后确认成功；重试仍使用同一元数据。 */
    @PostMapping(SecurityMutationTransport.BLOCK_PATH)
    public R<Boolean> block(@Valid @RequestBody SecurityMutationRequest request, HttpServletRequest servlet) {
        transport.verify(servlet, request); mutations.block(request); return R.ok(true);
    }
    /** 依赖失败不能伪装成阻断成功。 */
    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    public org.springframework.http.ResponseEntity<R<Void>> unavailable(org.springframework.dao.DataAccessException exception) {
        Throwable root = exception;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        log.warn("[SecurityMutation] durable block unavailable, cause={}, sqlState={}, vendorCode={}", root.getClass().getSimpleName(),
                root instanceof java.sql.SQLException sql ? sql.getSQLState() : null,
                root instanceof java.sql.SQLException sql ? sql.getErrorCode() : null);
        return org.springframework.http.ResponseEntity.status(503).body(R.error(com.ingot.framework.commons.constants.SecurityMutationConstants.UNAVAILABLE_CODE, com.ingot.framework.commons.constants.SecurityMutationConstants.UNAVAILABLE_MESSAGE));
    }
    /** 请求体/校验错误属于400，不能伪装成存储不可用。 */
    @ExceptionHandler({org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.bind.MethodArgumentNotValidException.class, jakarta.validation.ConstraintViolationException.class})
    public org.springframework.http.ResponseEntity<com.ingot.framework.commons.model.support.R<Void>> invalidRequest() {
        var error = com.ingot.framework.commons.model.bff.BffErrorCode.INVALID_REQUEST;
        return org.springframework.http.ResponseEntity.badRequest().body(com.ingot.framework.commons.model.support.R.error(error.getCode(), error.getText()));
    }

}
