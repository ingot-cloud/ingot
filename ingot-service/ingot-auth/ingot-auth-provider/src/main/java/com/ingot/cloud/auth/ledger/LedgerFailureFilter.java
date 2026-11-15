package com.ingot.cloud.auth.ledger;

import java.io.IOException;
import com.ingot.framework.commons.model.bff.BffErrorCode;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * <p>认证过滤链中的数据库故障也返回503，不能被当作密码错误或签发空身份。</p>
 * @author jy
 * @since 1.0.0
 */
@Component @Order(Ordered.HIGHEST_PRECEDENCE)
@lombok.extern.slf4j.Slf4j
public class LedgerFailureFilter extends OncePerRequestFilter {
    private static final int MAX_CAUSE_DEPTH = 16;
    private static final int MAX_LOCAL_FRAMES = 4;
    /** 只有未提交响应可以安全映射；日志不包含凭据和底层SQL。 */
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        try { chain.doFilter(request, response); }
        catch (RuntimeException exception) {
            if (!unavailable(exception) || response.isCommitted()) throw exception;
            logFailure(exception);
            var error = BffErrorCode.AUTH_UNAVAILABLE;
            response.resetBuffer(); response.setStatus(error.getHttpStatus()); response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(java.nio.charset.StandardCharsets.UTF_8.name());
            response.getWriter().write("{\"code\":\"" + error.getCode() + "\",\"message\":\"" + error.getText() + "\"}");
        }
    }
    private void logFailure(RuntimeException exception) {
        Throwable root = exception;
        String state = null;
        Integer databaseCode = null;
        int depth = 0;
        for (Throwable cause = exception; cause != null && depth++ < MAX_CAUSE_DEPTH; cause = cause.getCause()) {
            root = cause;
            if (cause instanceof java.sql.SQLException sql) {
                String candidate = sql.getSQLState();
                state = candidate != null && candidate.matches("[A-Z0-9]{5}") ? candidate : null;
                databaseCode = sql.getErrorCode();
            }
        }
        var location = java.util.Arrays.stream(exception.getStackTrace())
                .filter(frame -> frame.getClassName().startsWith(JdbcSecurityLedger.class.getPackageName()))
                .limit(MAX_LOCAL_FRAMES).toList();
        log.warn("[SecurityLedger] authentication storage unavailable, type={}, cause={}, sqlState={}, databaseCode={}, location={}",
                exception.getClass().getSimpleName(), root.getClass().getSimpleName(), state, databaseCode, location);
    }
    private boolean unavailable(Throwable error) { for (Throwable cause = error; cause != null; cause = cause.getCause()) if (cause instanceof DataAccessException) return true; return false; }
}
