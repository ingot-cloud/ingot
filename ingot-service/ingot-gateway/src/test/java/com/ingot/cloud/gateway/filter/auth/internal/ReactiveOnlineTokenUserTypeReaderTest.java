package com.ingot.cloud.gateway.filter.auth.internal;

import java.time.Instant;
import java.util.*;
import com.ingot.framework.commons.model.bff.AuthorityIdentity;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>实际AT权威校验不能降级为Redis副本或只凭sid补全身份。</p>
 * @author jy
 * @since 1.0.0
 */
class ReactiveOnlineTokenUserTypeReaderTest {
    @Test void admittedTokenReturnsAuthoritativeIdentity() {
        var authority = mock(ReactiveSessionAuthority.class);
        var identity = new AuthorityIdentity("sid", 9L, 42L, "client", "alice", "0", "0", null, Set.of(), List.of(), Instant.now(), Instant.now().plusSeconds(60));
        when(authority.access("token", "sid")).thenReturn(Mono.just(identity));
        assertSame(identity, new ReactiveOnlineTokenUserTypeReader(authority).readIdentity("token", "sid").block());
        verify(authority).access("token", "sid");
    }
    @Test void missingTokenIsNotAnIdentity() {
        var authority = mock(ReactiveSessionAuthority.class); when(authority.access("discarded", "sid")).thenReturn(Mono.empty());
        assertNull(new ReactiveOnlineTokenUserTypeReader(authority).readIdentity("discarded", "sid").block());
    }
    @Test void unavailableAuthorityDoesNotBecomeEmptyOrCachedIdentity() {
        var authority = mock(ReactiveSessionAuthority.class); when(authority.access("token", "sid")).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                () -> new ReactiveOnlineTokenUserTypeReader(authority).readIdentity("token", "sid").block()).getStatusCode());
    }
}
