package com.ingot.perf.fixture;

import com.ingot.cloud.gateway.filter.auth.internal.ReactiveSessionAuthority;
import com.ingot.framework.commons.model.bff.BffLedgerAction;
import com.ingot.framework.commons.model.bff.BffLedgerCommand;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import static com.ingot.perf.fixture.ProbeServer.ACCESS_TOKEN;
import static com.ingot.perf.fixture.ProbeServer.SID;
import static com.ingot.perf.fixture.ProbeServer.check;

/** Exercises the exact packaged Gateway caller with loopback HTTP responses. */
public final class GatewayProbe {
    private static final Duration WAIT = Duration.ofSeconds(5);

    public static void main(String[] args) throws Exception {
        try (var server = new ProbeServer()) {
            var authority = new ReactiveSessionAuthority(server.properties(Duration.ofSeconds(3)));
            var lazy = authority.access(ACCESS_TOKEN, SID);
            check(server.requests() == 0, "publisher assembly issued HTTP");
            check(lazy.block(WAIT).userId() == 900001L, "first HTTP result changed");
            check(lazy.block(WAIT).userId() == 900001L, "second subscription result changed");
            server.empty();
            check(authority.access(ACCESS_TOKEN, SID).block(WAIT) == null, "empty HTTP result changed");
            server.reply(401);
            expectStatus(authority.access(ACCESS_TOKEN, SID), 401);

            var timeout = new ReactiveSessionAuthority(server.properties(Duration.ofMillis(300)));
            var pending = server.hold();
            try {
                expectStatus(timeout.access(ACCESS_TOKEN, SID), 503);
                check(pending.entered().getCount() == 0, "timeout case did not reach HTTP fixture");
            } finally {
                pending.release().countDown();
            }

            var held = server.hold();
            var subscription = authority.access(ACCESS_TOKEN, SID).subscribe();
            try {
                check(held.entered().await(3, TimeUnit.SECONDS), "cancellation did not reach HTTP fixture");
                subscription.dispose();
            } finally {
                held.release().countDown();
            }
            server.reply(200);
            var command = new BffLedgerCommand();
            command.setAction(BffLedgerAction.READ_SESSION);
            command.setAppId("fixture-app");
            command.setId(SID);
            check(authority.bff(command).block(WAIT).isAccepted(), "BFF command result changed");
            check(server.requests() == 7, "unexpected Gateway transport request count");
        }
        System.out.println("Gateway probe: HTTP behavior verified");
    }

    private static void expectStatus(Mono<?> call, int status) {
        try {
            call.block(WAIT);
            throw new AssertionError("expected Gateway failure");
        } catch (ResponseStatusException result) {
            check(result.getStatusCode().value() == status, "Gateway status mapping changed");
        }
    }
}
