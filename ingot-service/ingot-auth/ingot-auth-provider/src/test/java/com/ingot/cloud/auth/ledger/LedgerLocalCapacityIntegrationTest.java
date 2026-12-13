package com.ingot.cloud.auth.ledger;

import java.security.Principal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import com.alibaba.druid.pool.DruidDataSource;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.authentication.AuthenticatedMemberBinder;
import com.ingot.framework.security.oauth2.server.authorization.session.concurrency.SessionConcurrencyRule;
import com.ingot.framework.security.oauth2.server.authorization.token.AbsoluteTokenExpiry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.client.*;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 隔离 MySQL 容量实验。只测 Auth 进程内账本，不推断 Gateway 或正式部署的 QPS。 */
@EnabledIfEnvironmentVariable(named = "LEDGER_TEST_CAPACITY", matches = "true")
class LedgerLocalCapacityIntegrationTest extends LedgerMysqlFixture {
    private static final int SIZE = 100_000;
    private final RegisteredClient client = RegisteredClient.withId("registered").clientId("client")
            .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN).redirectUri("https://example.test/callback")
            .tokenSettings(TokenSettings.builder().reuseRefreshTokens(false).build()).scope("system").build();
    private final Instant issued = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    private final Instant cutoff = issued.plusSeconds(3600);

    private DruidDataSource pool(int limit) {
        var pool = new DruidDataSource();
        pool.setUrl(dataSource.getUrl());
        pool.setUsername(dataSource.getUsername());
        pool.setPassword(dataSource.getPassword());
        pool.setMaxActive(limit);
        pool.setMaxWait(5000);
        return pool;
    }

    private LedgerAuthorizations service(DruidDataSource pool) {
        var clients = new InMemoryRegisteredClientRepository(client);
        return new LedgerAuthorizations(store(INCARNATION, true, true, pool), new LedgerAuthorizationCodec(clients),
                clients, mock(AuthenticatedMemberBinder.class), user -> SessionConcurrencyRule.unlimited(), Set.of());
    }

    @Test
    void measurePopulatedLedger() throws Exception {
        try (var workers = Executors.newFixedThreadPool(24)) {
            try (var pool = pool(24)) {
                seed(workers, service(pool));
                verifyPopulation();
                for (int rate : new int[]{100, 200, 167, 1667}) {
                    measure(workers, List.of(service(pool)), rate, rate == 1667 ? 10 : 20, 0, 0);
                }
            }
            // 仅重建应用侧连接池，不清空 MySQL 缓冲池或安全数据。
            for (int i = 0; i < 3; i++) {
                try (var fresh = pool(8)) {
                    measure(workers, List.of(service(fresh)), 100, 10, 0, i * 1000);
                }
            }
            try (var one = pool(8); var two = pool(8)) {
                var first = service(one);
                var second = service(two);
                try (var three = pool(8)) {
                    measure(workers, List.of(first, second, service(three)), 1667, 10, 111, 0);
                }
                measure(workers, List.of(first, second), 1667, 10, 111, 1110);
            }
            verifyPopulation();
        }
    }

    private void verifyPopulation() {
        String live = "SELECT COUNT(DISTINCT s.subject_id) FROM auth_security_session s "
                + "JOIN auth_security_context c ON s.root_id=c.id AND c.current_sid=s.id "
                + "WHERE s.status='ACTIVE' AND c.status='ACTIVE' AND s.expires_at>UTC_TIMESTAMP(6)";
        assertEquals(SIZE, jdbc.queryForObject(live, Integer.class));
    }

    private void seed(ExecutorService workers, LedgerAuthorizations service) throws Exception {
        long start = System.nanoTime();
        for (int base = 0; base < SIZE; base += 1000) {
            var pending = new ArrayList<Future<?>>();
            for (int n = base + 1; n <= base + 1000; n++) {
                int id = n;
                pending.add(workers.submit(() -> service.save(fixture(id))));
            }
            for (var task : pending) task.get();
        }
        System.out.printf("seed rows=%d elapsedMs=%d%n", SIZE, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }

    private void measure(ExecutorService workers, List<LedgerAuthorizations> services, int reads, int seconds,
                         int refreshes, int offset) throws Exception {
        var access = new ArrayList<Future<Long>>();
        var writes = new ArrayList<Future<Long>>();
        long origin = System.nanoTime();
        for (int second = 0; second < seconds; second++) {
            for (int tick = 0; tick < reads; tick++) {
                long scheduled = origin + TimeUnit.SECONDS.toNanos(second) + tick * 1_000_000_000L / reads;
                TimeUnit.NANOSECONDS.sleep(scheduled - System.nanoTime());
                int n = second * reads + tick;
                var reader = services.get(n % services.size());
                int id = ((n + offset) * 7919) % SIZE + 1;
                access.add(workers.submit(() -> {
                    var online = reader.resolveAccessToken("at-" + id, "sid-" + id).orElseThrow();
                    assertEquals((long) id, online.getUserId());
                    return System.nanoTime() - scheduled;
                }));
                if (tick * refreshes / reads != (tick + 1) * refreshes / reads) {
                    int rotation = offset + writes.size() + 1;
                    var writer = services.get(writes.size() % services.size());
                    writes.add(workers.submit(() -> {
                        rotate(writer, rotation);
                        return System.nanoTime() - scheduled;
                    }));
                }
            }
        }
        report("read", services.size(), reads, access);
        if (!writes.isEmpty()) report("rotate", services.size(), refreshes, writes);
        assertEquals(seconds * refreshes, writes.size());
    }

    private void rotate(LedgerAuthorizations service, int id) {
        var grant = service.findByToken("rt-" + id, OAuth2TokenType.REFRESH_TOKEN);
        assertNotNull(grant);
        service.save(OAuth2Authorization.from(grant)
                .token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "next-at-" + id, issued, cutoff, Set.of("system")))
                .refreshToken(new OAuth2RefreshToken("next-rt-" + id, issued, cutoff)).build());
        assertNull(service.findByToken("rt-" + id, OAuth2TokenType.REFRESH_TOKEN));
        assertNotNull(service.findByToken("next-rt-" + id, OAuth2TokenType.REFRESH_TOKEN));
    }

    private void report(String kind, int pools, int rate, List<Future<Long>> jobs) throws Exception {
        long[] elapsed = new long[jobs.size()];
        for (int n = 0; n < elapsed.length; n++) elapsed[n] = jobs.get(n).get();
        Arrays.sort(elapsed);
        System.out.printf("authority-local kind=%s pools=%d rate=%d samples=%d p50us=%d p95us=%d p99us=%d%n",
                kind, pools, rate, elapsed.length, percentile(elapsed, 50), percentile(elapsed, 95), percentile(elapsed, 99));
    }

    private long percentile(long[] values, int pct) {
        return TimeUnit.NANOSECONDS.toMicros(values[(values.length * pct + 99) / 100 - 1]);
    }

    private OAuth2Authorization fixture(long id) {
        long tenant = 1 + (id - 1) % 20;
        var identity = new AuthorizationContext(AuthorizationDomain.TENANT, Long.toString(tenant), Long.toString(id), Long.toString(id));
        var user = InUser.stateless(id, tenant, "client", "0", "0", "account-" + id, List.of(), List.of(), Map.of())
                .toBuilder().authorizationContext(identity).build();
        var principal = UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
        return OAuth2Authorization.withRegisteredClient(client).id("sid-" + id).principalName(user.getUsername())
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).authorizedScopes(Set.of("system"))
                .attribute(Principal.class.getName(), principal).attribute(AbsoluteTokenExpiry.ATTRIBUTE, cutoff.getEpochSecond())
                .token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "at-" + id, issued, cutoff, Set.of("system")))
                .refreshToken(new OAuth2RefreshToken("rt-" + id, issued, cutoff)).build();
    }
}
