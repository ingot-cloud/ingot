package com.ingot.perf.fixture;

import com.ingot.framework.security.oauth2.server.authorization.RemoteSessionAuthority;
import com.ingot.framework.security.oauth2.server.authorization.SessionAuthorityUnavailableException;
import java.time.Duration;

import static com.ingot.perf.fixture.ProbeServer.ACCESS_TOKEN;
import static com.ingot.perf.fixture.ProbeServer.SID;
import static com.ingot.perf.fixture.ProbeServer.check;

/** Exercises the exact packaged resource caller with loopback HTTP responses. */
public final class ResourceProbe {
    public static void main(String[] args) throws Exception {
        try (var server = new ProbeServer()) {
            var authority = new RemoteSessionAuthority(server.properties(Duration.ofSeconds(3)));
            check(authority.resolveAccessToken(null, SID).isEmpty(), "null token produced an identity");
            check(server.requests() == 0, "null token issued HTTP");
            check(authority.resolveAccessToken(ACCESS_TOKEN, SID).orElseThrow().getUserId() == 900001L,
                    "blocking HTTP result changed");
            server.reply(403);
            check(authority.resolveAccessToken(ACCESS_TOKEN, SID).isEmpty(), "403 mapping changed");
            server.reply(503);
            expectUnavailable(authority);

            var timeout = new RemoteSessionAuthority(server.properties(Duration.ofMillis(300)));
            var pending = server.hold();
            try {
                expectUnavailable(timeout);
                check(pending.entered().getCount() == 0, "timeout case did not reach HTTP fixture");
            } finally {
                pending.release().countDown();
            }
            check(server.requests() == 4, "unexpected resource transport request count");
        }
        System.out.println("Resource probe: HTTP behavior verified");
    }

    private static void expectUnavailable(RemoteSessionAuthority authority) {
        try {
            authority.resolveAccessToken(ACCESS_TOKEN, SID);
            throw new AssertionError("expected resource failure");
        } catch (SessionAuthorityUnavailableException expected) {
            // The caller keeps its standard failure contract.
        }
    }
}
