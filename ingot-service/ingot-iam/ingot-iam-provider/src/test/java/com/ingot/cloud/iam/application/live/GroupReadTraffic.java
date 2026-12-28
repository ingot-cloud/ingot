package com.ingot.cloud.iam.application.live;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.stream.IntStream;

import com.fasterxml.jackson.databind.JsonNode;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>多用户分页与改名并行。最后一名成员交替命中和移出全部宽搜索词，按请求可见的提交区间校验。</p>
 * @author jy
 * @since 1.0.0
 */
final class GroupReadTraffic {
    static final int USERS = 8;
    static final int ACCOUNT = 15000;
    static final int MEMBER = 16000;
    private static final int BASE = 21000000;
    private static final int SIZE = 100000;
    private static final List<String> WRITERS = List.of("owner-a", "member-a", "delegate-a");
    private static final int PAGE_SIZE = 20;
    private static final List<String> TERMS = List.of("M", "e", "m", "b", "r", "Me", "em", "mb", "be", "er",
            "Mem", "emb", "mbe", "ber", "Memb", "embe", "mber");

    /** 每个场景只发这一种查询。 */
    enum Scenario { WIDE, SCOPE, SCOPE_SEARCH }

    /** 稀疏编号仍保持原奇偶范围，分散来源让单个部门只覆盖组内一成人。 */
    enum Profile {
        STANDARD(1, false), SPARSE(7, false), DISTRIBUTED(1, true), SPARSE_DISTRIBUTED(7, true);

        final int step;
        final boolean distributed;

        Profile(int step, boolean distributed) {
            this.step = step;
            this.distributed = distributed;
        }

        int member(int ordinal) {
            return BASE + step * ordinal;
        }

        int target(int lane) {
            return member(SIZE - 1 - lane);
        }
    }

    /** 通过实际 HTTP 接口发起请求并检查状态码。 */
    @FunctionalInterface
    interface Request {
        JsonNode send(int port, String actor, String method, String path, Object body) throws Exception;
    }

    private final Scenario scenario;
    private final Request http;
    private final java.util.concurrent.atomic.LongAdder changedPages = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder currentPages = new java.util.concurrent.atomic.LongAdder();
    private final Profile profile;
    private final AtomicIntegerArray committed;
    private final AtomicIntegerArray issued;

    GroupReadTraffic(Scenario scenario, Profile profile, int writerCount, Request http) {
        this.scenario = scenario;
        this.profile = profile;
        this.http = http;
        if (writerCount < 1 || writerCount > WRITERS.size()) throw new IllegalArgumentException("写入人数应为 1 到 3");
        committed = new AtomicIntegerArray(writerCount);
        issued = new AtomicIntegerArray(writerCount);
    }

    static void register(Map<String, AuthorizationContext> actors) {
        for (int i = 0; i < USERS; i++) {
            actors.put(actor(i), new AuthorizationContext(AuthorizationDomain.TENANT, "10",
                    Integer.toString(ACCOUNT + i), Integer.toString(MEMBER + i)));
        }
    }

    static String actor(int i) {
        return "rw-" + i;
    }

    // 只有末位成员会从结果中消失。其他写端独立改名，始终命中全部宽词。
    private String name(int lane, int version) {
        if (lane == 0 && version % 2 != 0) return "X " + version;
        return "Member " + (SIZE - 1 - lane) + (version == 0 ? "" : " " + version);
    }

    List<GroupReadLoad.Read> writers() {
        return IntStream.range(0, committed.length()).<GroupReadLoad.Read>mapToObj(lane ->
                (sequence, port) -> write(lane, sequence, port)).toList();
    }

    private void write(int lane, int sequence, int port) throws Exception {
        assertEquals(sequence, committed.get(lane));
        int next = sequence + 1;
        issued.set(lane, next);
        var result = http.send(port, WRITERS.get(lane), "PATCH", "/v1/tenant/members/" + profile.target(lane),
                Map.of("expectedVersion", Integer.toString(sequence), "displayName", name(lane, next)));
        assertEquals(next, result.path("version").asInt(-1));
        assertEquals(name(lane, next), result.at("/record/displayName").asText());
        committed.set(lane, next);
    }

    void check(int index, int port) throws Exception {
        int pages = pages();
        int page = index % 19 == 0 ? pages : 1 + index * 37 % pages;
        read(index, port, page);
    }

    private int pages() {
        return (scenario == Scenario.WIDE ? SIZE : SIZE / 2) / PAGE_SIZE;
    }

    /** 要求压测期间实际读到过末行改名以及恢复命中的两个状态。 */
    void verifyChanges() {
        System.out.println("IAM_GROUP_RW_VISIBLE changed=" + changedPages.sum() + " restored=" + currentPages.sum());
        assertTrue(changedPages.sum() > 0 && currentPages.sum() > 0);
    }

    /** 各写端已收齐回包后对账。提前停止时保留实际完成量，整场仍按原定时长验收。 */
    int completedWrites() {
        int count = committed.get(0);
        for (int lane = 0; lane < committed.length(); lane++) {
            assertEquals(count, issued.get(lane));
            assertEquals(count, committed.get(lane));
        }
        return count;
    }

    void verifyAll(int port) throws Exception {
        int pages = pages();
        for (int user = 0; user < USERS; user++) {
            read(user, port, pages);
            read(user, port, pages + 1);
        }
    }

    /** 独立的只读接流检查。每节点串行，所有用户与检索词交叉覆盖，失败则停止，不能推进写序号。 */
    void verifyReadiness(int[] ports) throws Exception {
        long start = System.nanoTime();
        int checks = USERS * (scenario == Scenario.SCOPE ? 1 : TERMS.size());
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs = new java.util.ArrayList<java.util.concurrent.Callable<Void>>();
            for (int port : ports) {
                jobs.add(() -> {
                    for (int i = 0; i < checks; i++) {
                        check(i, port);
                        var member = http.send(port, "owner-a", "GET", "/v1/tenant/members/" + profile.target(0), null);
                        assertEquals(0, member.path("version").asInt(-1));
                        assertEquals(name(0, 0), member.at("/record/displayName").asText());
                    }
                    return null;
                });
            }
            for (var job : executor.invokeAll(jobs, 60, java.util.concurrent.TimeUnit.SECONDS)) job.get();
        }
        System.out.printf("IAM_GROUP_RW_READY nodes=%d pages=%d details=%d elapsedMs=%d%n", ports.length,
                checks * ports.length, checks * ports.length, (System.nanoTime() - start) / 1_000_000);
    }

    private void read(int index, int port, int page) throws Exception {
        boolean scoped = scenario != Scenario.WIDE;
        boolean search = scenario != Scenario.SCOPE;
        int user = index % USERS;
        int stride = scoped ? 2 : 1;
        int parity = scoped ? user % 2 : 0;
        String path = "/v1/tenant/groups/5220/effective-members?pageSize=20&page=" + page
                + (search ? "&name=" + TERMS.get(index % TERMS.size()) : "");
        int[] low = new int[committed.length()];
        for (int i = 0; i < low.length; i++) low[i] = committed.get(i);
        var data = http.send(port, actor(user), "GET", path, null);
        int[] high = new int[low.length];
        for (int i = 0; i < high.length; i++) high[i] = issued.get(i);
        int total = data.path("total").asInt(-1);
        int offset = (page - 1) * PAGE_SIZE;
        var rows = data.path("items");
        assertTrue(rows.isArray());
        assertTrue(total >= 0 && total <= SIZE / stride);
        assertEquals(Math.clamp(total - offset, 0, PAGE_SIZE), rows.size());
        String changed = null;
        for (int row = 0; row < rows.size(); row++) {
            int n = (offset + row) * stride + parity;
            var item = rows.get(row);
            assertEquals(profile.member(n), item.at("/member/id").asInt());
            assertEquals(n >= 2000 && n < 14250, item.at("/membership/direct").booleanValue());
            var sources = item.at("/membership/departments");
            assertEquals(1, sources.size());
            var rule = sources.get(0);
            assertEquals(profile.distributed ? 5500 + n % 10 : 5307, rule.path("id").asInt(-1));
            assertEquals(profile.distributed ? "Distributed " + n % 10 : "Dept 7", rule.path("name").asText());
            assertTrue(rule.path("includeDescendants").isBoolean());
            assertEquals(!profile.distributed, rule.path("includeDescendants").booleanValue());
            String actual = item.at("/member/displayName").asText();
            int lane = SIZE - 1 - n;
            if (lane == 0) {
                changed = actual;
            } else if (lane < low.length) {
                assertTrue(IntStream.rangeClosed(low[lane], high[lane]).anyMatch(v -> actual.equals(name(lane, v))),
                        "并发改名不在该成员的可见版本区间内");
            } else {
                assertEquals("Member " + n, actual);
            }
        }
        // 总数与最后一行必须能由同一个提交版本解释。偶数部门从来没有最后一名成员。
        for (int version = low[0]; version <= high[0]; version++) {
            boolean missing = search && (!scoped || parity == 1) && version % 2 == 1;
            if (total == SIZE / stride - (missing ? 1 : 0)
                    && (changed == null || changed.equals(name(0, version)))) {
                if (page == pages() && version > 0 && (changed != null || missing)) {
                    if (version % 2 == 1) changedPages.increment();
                    else currentPages.increment();
                }
                return;
            }
        }
        fail("分页总数或末行不在请求期间的可见版本内");
    }
}
