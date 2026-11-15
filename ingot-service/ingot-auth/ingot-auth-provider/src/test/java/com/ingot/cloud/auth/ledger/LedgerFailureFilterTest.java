package com.ingot.cloud.auth.ledger;

import java.sql.SQLException;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>存储故障保持503，诊断仅保留类型、SQLState和位置，不记录SQL、凭据或会话值。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerFailureFilterTest {
    @Test
    void storageDiagnosticsNeverContainCredentialOrSqlText() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(LedgerFailureFilter.class);
        var appender = new ListAppender<ILoggingEvent>(); appender.start(); logger.addAppender(appender);
        try {
            var request = new MockHttpServletRequest("POST", "/oauth2/token");
            request.addHeader("Authorization", "Bearer private-header-credential");
            var response = new MockHttpServletResponse();
            new LedgerFailureFilter().doFilter(request, response, (input, output) -> {
                throw new DataAccessResourceFailureException("private-query-credential",
                        new SQLException("private-result-sid", "40001", 1213));
            });
            assertEquals(503, response.getStatus()); assertTrue(response.getContentAsString().contains("BFF_AUTH_UNAVAILABLE"));
            String logs = appender.list.stream().map(ILoggingEvent::getFormattedMessage).collect(java.util.stream.Collectors.joining());
            assertTrue(logs.contains("sqlState=40001")); assertTrue(logs.contains("databaseCode=1213"));
            assertFalse(logs.contains("private-"));
        } finally { logger.detachAppender(appender); appender.stop(); }
    }

    @Test
    void nonStorageFailureKeepsOriginalException() {
        var failure = new IllegalStateException("fixture");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> new LedgerFailureFilter().doFilter(
                new MockHttpServletRequest(), new MockHttpServletResponse(), (request, response) -> { throw failure; })));
    }
}
