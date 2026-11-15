package com.ingot.cloud.auth.ledger;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2TokenRevocationAuthenticationToken;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>标准撤销不能用未认证主体替代注册客户端，也不能吞掉持久存储故障。</p>
 * @author jy
 * @since 1.0.0
 */
class LedgerTokenRevocationProviderTest {
    @Test
    void rejectsNonClientAndUnauthenticatedClientBeforeReadingLedger() {
        var authorizations = mock(LedgerAuthorizations.class);
        var provider = new LedgerTokenRevocationProvider(authorizations);
        var user = UsernamePasswordAuthenticationToken.authenticated("user", null, java.util.List.of());
        var client = new OAuth2ClientAuthenticationToken("client", org.springframework.security.oauth2.core.ClientAuthenticationMethod.CLIENT_SECRET_BASIC, null, java.util.Map.of());
        for (var principal : java.util.List.of(user, client)) {
            var error = assertThrows(OAuth2AuthenticationException.class, () -> provider.authenticate(new OAuth2TokenRevocationAuthenticationToken("token", principal, null)));
            assertEquals(OAuth2ErrorCodes.INVALID_CLIENT, error.getError().getErrorCode());
        }
        verifyNoInteractions(authorizations);
    }

    @Test
    void persistenceFailureCannotBecomeSuccessfulRevocation() {
        var authorizations = mock(LedgerAuthorizations.class);
        doThrow(new DataAccessResourceFailureException("isolated unavailable storage")).when(authorizations).revokeToken("token", "registered");
        var registered = org.springframework.security.oauth2.server.authorization.client.RegisteredClient.withId("registered").clientId("client")
                .clientAuthenticationMethod(org.springframework.security.oauth2.core.ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(org.springframework.security.oauth2.core.AuthorizationGrantType.REFRESH_TOKEN).build();
        var principal = new OAuth2ClientAuthenticationToken(registered, org.springframework.security.oauth2.core.ClientAuthenticationMethod.CLIENT_SECRET_BASIC, null);
        var request = new OAuth2TokenRevocationAuthenticationToken("token", principal, null);
        assertThrows(DataAccessResourceFailureException.class, () -> new LedgerTokenRevocationProvider(authorizations).authenticate(request));
    }
}
