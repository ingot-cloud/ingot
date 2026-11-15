package com.ingot.cloud.auth.web.inner;

import com.ingot.cloud.auth.ledger.AuthorityServiceVerifier;
import com.ingot.cloud.auth.service.biz.OrganizationSessionService;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.BffErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * <p>内部候选保存的过时授权属于上下文冲突，数据库和签发依赖故障仍为503。</p>
 * @author jy
 * @since 1.0.0
 */
class InnerOrganizationFailureContractTest {
    private final InnerOrganizationSessionAPI api = new InnerOrganizationSessionAPI(
            mock(OrganizationSessionService.class), mock(AuthorityServiceVerifier.class));

    @Test
    void staleCandidateGrantIsConflictRatherThanDependencyOutage() {
        var response = api.failure(new OAuth2AuthenticationException(new OAuth2Error(OAuth2ErrorCodes.INVALID_GRANT)));
        assertEquals(409, response.getStatusCode().value());
        assertEquals(BffErrorCode.CONTEXT_CHANGED.getCode(), response.getBody().getCode());
    }

    @Test
    void invalidCurrentTokenKeepsAuthenticationFailure() {
        var response = api.failure(new BizException(BffErrorCode.TOKEN_INVALID));
        assertEquals(401, response.getStatusCode().value());
        assertEquals(BffErrorCode.TOKEN_INVALID.getCode(), response.getBody().getCode());
    }

    @Test
    void databaseAndSigningOutagesStillFailUnavailable() {
        for (var failure : new RuntimeException[]{new DataAccessResourceFailureException("fixture"),
                new OAuth2AuthenticationException(new OAuth2Error(OAuth2ErrorCodes.SERVER_ERROR)),
                new OAuth2AuthenticationException(new OAuth2Error(OAuth2ErrorCodes.INVALID_GRANT), "fixture",
                        new DataAccessResourceFailureException("fixture"))}) {
            var response = api.failure(failure);
            assertEquals(503, response.getStatusCode().value());
            assertEquals(BffErrorCode.AUTH_UNAVAILABLE.getCode(), response.getBody().getCode());
        }
    }
}
