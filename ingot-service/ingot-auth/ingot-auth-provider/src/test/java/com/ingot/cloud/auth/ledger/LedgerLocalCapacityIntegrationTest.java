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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.ToLongFunction;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
    private final Instant cutoff = issued.plusSeconds(
            Boolean.parseBoolean(System.getenv("LEDGER_TEST_CAPACITY_MIXED")) ? 3 * 3600 : 3600);

    @Override
    protected boolean standalone() {
        return !Boolean.parseBoolean(System.getenv("LEDGER_TEST_CAPACITY_GR"));
    }

    @Override
    protected DruidDataSource pool(int limit) {
        var pool = super.pool(limit);
        pool.getProxyFilters().add(new AuthJdbcMetrics(new SimpleMeterRegistry()));
        return pool;
    }

    private record Participant(DruidDataSource pool, LedgerAuthorizations ledger) {}

    private Participant service(DruidDataSource pool) {
        var clients = new InMemoryRegisteredClientRepository(client);
        var ledger = new LedgerAuthorizations(store(INCARNATION, standalone(), true, pool),
                new LedgerAuthorizationCodec(clients), clients, mock(AuthenticatedMemberBinder.class),
                user -> SessionConcurrencyRule.unlimited(), Set.of());
        return new Participant(pool, ledger);
    }

    @Test
    void measurePopulatedLedger() throws Exception {
        try (var workers = Executors.newFixedThreadPool(24)) {
            try (var pool = pool(24)) {
                seed(workers, service(pool).ledger());
                verifyPopulation(0);
                for (int rate : new int[]{100, 200, 167, 1667}) {
                    measure(workers, List.of(service(pool)), rate, rate == 1667 ? 10 : 20, 0, 0, null);
                }
            }
            // 仅重建应用侧连接池，不清空 MySQL 缓冲池或安全数据。
            for (int i = 0; i < 3; i++) {
                try (var fresh = pool(8)) {
                    measure(workers, List.of(service(fresh)), 100, 10, 0, i * 1000, null);
                }
            }
            try (var one = pool(8); var two = pool(8)) {
                var first = service(one);
                var second = service(two);
                try (var three = pool(8)) {
                    measure(workers, List.of(first, second, service(three)), 1667, 10, 111, 0, null);
                }
                measure(workers, List.of(first, second), 1667, 10, 111, 1110, null);
            }
            verifyPopulation(2220);
        }
    }

    /** 每组都重建连接池，轮换执行顺序，区分池数和总连接上限的影响。 */
    @Test
    @EnabledIfEnvironmentVariable(named = "LEDGER_TEST_POOL_BUDGETS", matches = "true")
    void comparePoolBudgets() throws Exception {
        record Budget(int pools, int limit) {}
        var budgets = List.of(new Budget(3, 8), new Budget(2, 8), new Budget(2, 12));
        try (var workers = Executors.newFixedThreadPool(24)) {
            try (var pool = pool(24)) {
                seed(workers, service(pool).ledger());
                verifyPopulation(0);
            }
            int rotated = 0;
            for (int round = 0; round < budgets.size(); round++) {
                for (int index = 0; index < budgets.size(); index++) {
                    var budget = budgets.get((round + index) % budgets.size());
                    String stage = "round-" + round + "-" + budget.pools() + "x" + budget.limit();
                    try (var first = pool(budget.limit()); var second = pool(budget.limit());
                         var third = budget.pools() == 3 ? pool(budget.limit()) : null) {
                        var pools = third == null ? List.of(first, second) : List.of(first, second, third);
                        var services = pools.stream().map(this::service).toList();
                        rotated = phase(workers, services, stage, 1667, 111, 30, rotated);
                        for (int i = 0; i < pools.size(); i++) {
                            var ds = pools.get(i);
                            System.out.printf("authority-pool stage=%s index=%d limit=%d peak=%d borrows=%d waits=%d waitMs=%d%n",
                                    stage, i, ds.getMaxActive(), ds.getActivePeak(), ds.getConnectCount(),
                                    ds.getNotEmptyWaitCount(), ds.getNotEmptyWaitMillis());
                        }
                    }
                }
            }
            assertEquals(29_970, rotated);
            verifyPopulation(rotated);
        }
    }

    /** 只复测 P02 的到达量和时长。独立 RT 池每个授权只轮换一次，不经过浏览器或网关。 */
    @Test
    @EnabledIfEnvironmentVariable(named = "LEDGER_TEST_CAPACITY_MIXED", matches = "true")
    void measureMixedLedgerTraffic() throws Exception {
        try (var workers = Executors.newFixedThreadPool(24)) {
            try (var pool = pool(24)) {
                seed(workers, service(pool).ledger());
                verifyPopulation(0);
            }
            int rotated = 0;
            for (int i = 0; i < 3; i++) {
                try (var fresh = pool(8)) {
                    rotated = phase(workers, List.of(service(fresh)), "fresh-" + i, 100, 5, 180, rotated);
                }
            }
            try (var one = pool(8); var two = pool(8); var three = pool(8)) {
                var services = List.of(service(one), service(two), service(three));
                rotated = phase(workers, services, "steady", 100, 5, 1800, rotated);
                for (int i = 0; i < 3; i++) {
                    rotated = phase(workers, services, "peak-" + i, 200, 10, 240, rotated);
                    rotated = phase(workers, services, "recover-" + i, 100, 5, 300, rotated);
                }
                rotated = phase(workers, services, "refresh", 100, 20, 60, rotated);
                rotated = phase(workers, services, "recover-refresh", 100, 5, 240, rotated);
            }
            assertEquals(25_800, rotated);
            verifyPopulation(rotated);
        }
    }

    private int phase(ExecutorService workers, List<Participant> services, String stage,
                      int reads, int rotations, int seconds, int offset) throws Exception {
        int end = offset + rotations * seconds;
        assertTrue(end <= SIZE);
        System.out.printf("authority-phase stage=%s reads=%d refreshes=%d seconds=%d%n", stage, reads, rotations, seconds);
        long started = System.nanoTime();
        measure(workers, services, reads, seconds, rotations, offset, stage);
        System.out.printf("authority-complete stage=%s elapsedMs=%d%n", stage,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        return end;
    }

    /** 造数和每次刷新都写一份身份任务。没有消费者，任何额外通道或遗漏都会影响终态对账。 */
    private void verifyPopulation(int rotations) {
        String live = "SELECT COUNT(DISTINCT s.subject_id) FROM auth_security_session s "
                + "JOIN auth_security_context c ON s.root_id=c.id AND c.current_sid=s.id "
                + "WHERE s.status='ACTIVE' AND c.status='ACTIVE' AND s.expires_at>UTC_TIMESTAMP(6)";
        assertEquals(SIZE, jdbc.queryForObject(live, Integer.class));
        int saves = SIZE + rotations;
        record Tokens(int total, int access, int activeRefresh, int consumedRefresh) {}
        var tokens = jdbc.queryForObject("""
                SELECT COUNT(*),
                    SUM(token_type = 'access_token'),
                    SUM(token_type = 'refresh_token' AND status = 'ACTIVE'),
                    SUM(token_type = 'refresh_token' AND status = 'CONSUMED')
                FROM auth_security_token
                """, (rs, row) -> new Tokens(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)));
        assertEquals(new Tokens(2 * saves, saves, SIZE, rotations), tokens);
        record Tasks(int total, int pendingSecurity, int projections) {}
        var tasks = jdbc.queryForObject("""
                SELECT COUNT(*), SUM(outbox_channel = 'SECURITY' AND status = 'PENDING'),
                    SUM(outbox_channel = 'PROJECTION')
                FROM auth_security_outbox
                """, (rs, row) -> new Tasks(rs.getInt(1), rs.getInt(2), rs.getInt(3)));
        assertEquals(new Tasks(saves, saves, 0), tasks);
        System.out.printf("authority-inventory sessions=%d tokens=%d activeRefresh=%d consumedRefresh=%d security=%d projections=%d%n",
                SIZE, tokens.total(), tokens.activeRefresh(), tokens.consumedRefresh(), tasks.pendingSecurity(), tasks.projections());
        if (!standalone()) {
            assertThreeOnlineMembers();
            System.out.println("authority-topology online=3 primary=1");
        }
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

    private void measure(ExecutorService workers, List<Participant> services, int reads, int seconds,
                         int refreshes, int offset, String stage) throws Exception {
        var access = new ArrayList<Future<Timing>>();
        var writes = new ArrayList<Future<Timing>>();
        var firstFailure = new AtomicBoolean();
        String name = stage == null ? "local" : stage;
        long origin = System.nanoTime();
        for (int second = 0; second < seconds; second++) {
            for (int tick = 0; tick < reads; tick++) {
                long scheduled = origin + TimeUnit.SECONDS.toNanos(second) + tick * 1_000_000_000L / reads;
                TimeUnit.NANOSECONDS.sleep(scheduled - System.nanoTime());
                if (stage != null && tick == 0 && second % 5 == 0) samplePools(stage, services, second, origin);
                int n = second * reads + tick;
                int readPool = n % services.size();
                var reader = services.get(readPool);
                int id = (int) (((long) n + offset) * 7919 % SIZE) + 1;
                access.add(submit(workers, scheduled, () -> {
                    var online = reader.ledger().resolveAccessToken("at-" + id, "sid-" + id).orElseThrow();
                    assertEquals((long) id, online.getUserId());
                }, firstFailure, name, "read", readPool, reader.pool(), origin));
                if (tick * refreshes / reads != (tick + 1) * refreshes / reads) {
                    int rotation = offset + writes.size() + 1;
                    int writePool = writes.size() % services.size();
                    var writer = services.get(writePool);
                    writes.add(submit(workers, scheduled, () -> rotate(writer.ledger(), rotation),
                            firstFailure, name, "rotate", writePool, writer.pool(), origin));
                }
            }
        }
        assertEquals(seconds * reads, access.size());
        report(name, "read", services.size(), reads, access);
        if (!writes.isEmpty()) report(name, "rotate", services.size(), refreshes, writes);
        assertEquals(seconds * refreshes, writes.size());
        if (stage != null) samplePools(stage, services, seconds, origin);
    }

    /** 保留计划边界与实际采样时间，结束点在该阶段全部请求返回后。 */
    private void samplePools(String stage, List<Participant> services, int second, long origin) {
        for (int i = 0; i < services.size(); i++) {
            var pool = services.get(i).pool();
            System.out.printf("authority-sample stage=%s second=%d elapsedMs=%d index=%d active=%d limit=%d waiting=%d%n",
                    stage, second, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - origin), i, pool.getActiveCount(),
                    pool.getMaxActive(), pool.getWaitThreadCount());
        }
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

    record Timing(long dispatch, long queue, long execution) {
        long total() { return dispatch + queue + execution; }
    }

    private Future<Timing> submit(ExecutorService workers, long scheduled, Runnable task, AtomicBoolean firstFailure,
                                  String stage, String kind, int index, DruidDataSource pool, long origin) {
        long submitted = System.nanoTime();
        return workers.submit(() -> {
            long started = System.nanoTime();
            try {
                task.run();
                return new Timing(submitted - scheduled, started - submitted, System.nanoTime() - started);
            } catch (RuntimeException | Error error) {
                if (firstFailure.compareAndSet(false, true)) {
                    long failed = System.nanoTime();
                    System.out.printf("authority-failure stage=%s kind=%s index=%d elapsedMs=%d queueUs=%d executionUs=%d "
                                    + "active=%d limit=%d waiting=%d type=%s%n", stage, kind, index,
                            TimeUnit.NANOSECONDS.toMillis(failed - origin), TimeUnit.NANOSECONDS.toMicros(started - submitted),
                            TimeUnit.NANOSECONDS.toMicros(failed - started), pool.getActiveCount(), pool.getMaxActive(),
                            pool.getWaitThreadCount(), error.getClass().getSimpleName());
                }
                throw error;
            }
        });
    }

    private void report(String stage, String kind, int pools, int rate, List<Future<Timing>> jobs) throws Exception {
        var samples = new Timing[jobs.size()];
        for (int n = 0; n < samples.length; n++) samples[n] = jobs.get(n).get();
        String dimensions = "kind=" + kind + " pools=" + pools + " rate=" + rate;
        distribution("authority-local " + dimensions, samples, Timing::total);
        String label = "authority-timing stage=" + stage + " " + dimensions + " part=";
        distribution(label + "dispatch", samples, Timing::dispatch);
        distribution(label + "queue", samples, Timing::queue);
        distribution(label + "execution", samples, Timing::execution);
    }

    private void distribution(String label, Timing[] samples, ToLongFunction<Timing> part) {
        long[] elapsed = Arrays.stream(samples).mapToLong(part).sorted().toArray();
        System.out.printf("%s samples=%d p50us=%d p95us=%d p99us=%d%n", label, elapsed.length,
                percentile(elapsed, 50), percentile(elapsed, 95), percentile(elapsed, 99));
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
