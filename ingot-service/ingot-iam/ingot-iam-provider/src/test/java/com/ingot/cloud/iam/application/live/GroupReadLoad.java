package com.ingot.cloud.iam.application.live;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariPoolMXBean;

/** 对隔离 IAM 节点定时发起请求。过载拒发单独计错，不让慢响应降低后续计划速率。 */
final class GroupReadLoad {
    private static final int RATE = 100;
    private static final long SPACING = 1_000_000_000L / RATE;
    private static final int MAX_PENDING = 192;
    private final HikariPoolMXBean pool;
    private final ObjectMapper json;
    private final int[] ports;
    private final boolean skew;

    GroupReadLoad(HikariPoolMXBean pool, ObjectMapper json, int[] ports) {
        this.pool = pool;
        this.json = json;
        this.ports = ports;
        this.skew = ports.length > 1 && Boolean.parseBoolean(System.getenv("IAM_GROUP_FILTER_SKEW"));
    }

    private int node(int index) {
        if (!skew) return index % ports.length;
        return index % 10 < 8 ? 0 : 1 + (index / 10 * 2 + index % 10 - 8) % (ports.length - 1);
    }

    @FunctionalInterface
    interface Read {
        void check(int index, int port) throws Exception;
    }

    /** 按发送窗口收集完整延迟，窗口切换不等待上一批请求。只在整轮结束后排空。 */
    int run(String label, int round, int seconds, int windowSeconds, Read read) throws Exception {
        return run(label, round, seconds, windowSeconds, read, List.of());
    }

    /** 并发写入按独立序列执行，读侧按原计划发送，不等写入完成。 */
    int run(String label, int round, int seconds, int windowSeconds, Read read, List<Read> writers) throws Exception {
        int writerCount = writers.size();
        var windows = new ArrayList<Window>();
        var permits = new Semaphore(MAX_PENDING);
        var completed = new AtomicInteger();
        int completedAtBoundary = 0;
        int badWindows = 0;
        // 仅用于过载复盘。首次触发原门槛时即判失败，继续采样也不能转为通过。
        boolean observe = writerCount > 0 && Boolean.parseBoolean(System.getenv("IAM_GROUP_RW_OBSERVE"));
        int overloadedAt = 0;
        var failedRead = new java.util.concurrent.atomic.AtomicBoolean();
        long lastGc = gcMillis();
        long startMs = System.currentTimeMillis();
        long start = System.nanoTime() + SPACING;
        var writes = new ArrayList<java.util.concurrent.Future<?>>();
        // 每名操作者独立排队。同一个 200 ms 时点同时调度所有写端，慢写不能延后其他端的计划。
        List<ExecutorService> lanes = writers.stream().map(ignored -> Executors.newSingleThreadExecutor()).toList();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int second = 0; second < seconds; second += windowSeconds) {
                var window = new Window(windowSeconds * RATE, writerCount);
                windows.add(window);
                for (int slot = 0; slot < window.latencies.length; slot++) {
                    int index = second * RATE + slot;
                    long planned = start + index * SPACING;
                    waitUntil(planned);
                    if (writerCount > 0 && slot % READS_PER_WRITE == 0) {
                        int sequence = index / READS_PER_WRITE;
                        for (int i = 0; i < writerCount; i++) {
                            int entry = slot / READS_PER_WRITE * writerCount + i;
                            int port = ports[(sequence + i) % ports.length];
                            Read write = writers.get(i);
                            writes.add(lanes.get(i).submit(() -> {
                                long issued = System.nanoTime();
                                write.check(sequence, port);
                                window.writes[entry] = System.nanoTime() - planned;
                                window.writeWaits[entry] = issued - planned;
                                return null;
                            }));
                        }
                    }
                    if (pool != null) {
                        window.waiters = Math.max(window.waiters, pool.getThreadsAwaitingConnection());
                        window.active = Math.max(window.active, pool.getActiveConnections());
                    }
                    if (!permits.tryAcquire()) {
                        window.rejected++;
                        continue;
                    }
                    int position = slot;
                    executor.execute(() -> {
                        long sent = System.nanoTime();
                        window.dispatch[position] = sent - planned;
                        try {
                            read.check(index, ports[node(index)]);
                            window.latencies[position] = System.nanoTime() - planned;
                            completed.incrementAndGet();
                        } catch (AssertionError | Exception e) {
                            failedRead.set(true);
                            if (window.failures.incrementAndGet() == 1) {
                                System.err.println("IAM_FILTER_FAILURE case=" + label + " index=" + index
                                        + " type=" + e.getClass().getSimpleName());
                            }
                            window.failure = e.getClass().getSimpleName();
                        } finally {
                            permits.release();
                        }
                    });
                }
                waitUntil(start + (second + windowSeconds) * RATE * SPACING);
                // 下一窗沿用这次快照，统计堆和打印进度期间完成的请求也只计一次。
                int current = completed.get();
                window.finished = current - completedAtBoundary;
                completedAtBoundary = current;
                window.pending = MAX_PENDING - permits.availablePermits();
                var runtime = Runtime.getRuntime();
                window.heap = (runtime.totalMemory() - runtime.freeMemory()) >> 20;
                long gc = gcMillis();
                window.gc = gc - lastGc;
                lastGc = gc;
                boolean bad = window.finished < window.latencies.length * 0.95
                        || window.failures.get() > 0 || window.rejected > 0;
                badWindows = bad ? badWindows + 1 : 0;
                if (seconds > windowSeconds) {
                    System.out.printf("IAM_FILTER_PROGRESS seconds=%d ok=%d rejected=%d failed=%d pending=%d waiters=%d heapMiB=%d gcMs=%d%n",
                            second + windowSeconds, window.finished, window.rejected, window.failures.get(),
                            window.pending, window.waiters, window.heap, window.gc);
                }
                if (badWindows >= 2 && overloadedAt == 0) {
                    overloadedAt = second + windowSeconds;
                    System.out.println("IAM_FILTER_OVERLOAD seconds=" + overloadedAt);
                    if (!observe) break;
                }
                // 观察模式也不持续向错误服务施压。写积压超过两窗或读完成不足一半时保护退出。
                if (observe && (failedRead.get() || window.finished < window.latencies.length / 2
                        || writes.size() > 2 * window.writes.length
                        && writes.subList(writes.size() - 2 * window.writes.length - writerCount,
                                writes.size() - 2 * window.writes.length).stream().anyMatch(task -> !task.isDone()))) break;
            }
        } finally {
            lanes.forEach(ExecutorService::close);
        }
        double elapsed = (System.nanoTime() - start) / 1e9;
        for (var task : writes) task.get();
        int errors = seconds * RATE - completed.get();
        for (int i = 0; i < windows.size(); i++) {
            var w = windows.get(i);
            long[] times = Arrays.stream(w.latencies).filter(ms -> ms > 0).sorted().toArray();
            long[] dispatch = Arrays.stream(w.dispatch).filter(ns -> ns > 0).sorted().toArray();
            var row = new LinkedHashMap<String, Object>();
            row.put("case", label);
            row.put("round", round);
            row.put("window", i + 1);
            row.put("seconds", windowSeconds);
            row.put("scheduled", w.latencies.length);
            row.put("ok", times.length);
            row.put("rejected", w.rejected);
            row.put("failed", w.latencies.length - w.rejected - times.length);
            row.put("failure", w.failure);
            row.put("dispatchP99Ms", percentile(dispatch, .99));
            row.put("p50Ms", percentile(times, .50));
            row.put("p95Ms", percentile(times, .95));
            row.put("p99Ms", percentile(times, .99));
            if (writerCount > 0) {
                long[] delays = Arrays.stream(w.writes).sorted().toArray();
                row.put("writers", writerCount);
                row.put("writes", delays.length);
                row.put("writeP95Ms", percentile(delays, .95));
                row.put("writeP99Ms", percentile(delays, .99));
                row.put("writeMaxMs", percentile(delays, 1));
                // 保留从计划到完成的原指标，另拆分独立写线程的等待和 HTTP 往返（含响应校验）。
                long[] calls = new long[w.writes.length];
                for (int slot = 0; slot < calls.length; slot++) calls[slot] = w.writes[slot] - w.writeWaits[slot];
                if (i == 0) {
                    // 全部请求完成后按计划发送秒分桶，保留冷启动积压的形成和消退过程。
                    var readP95 = new double[windowSeconds];
                    for (int second = 0; second < windowSeconds; second++) {
                        long[] reads = Arrays.stream(w.latencies, second * RATE, (second + 1) * RATE)
                                .filter(ns -> ns > 0).sorted().toArray();
                        readP95[second] = percentile(reads, .95);
                    }
                    row.put("firstWindowReadP95MsBySecond", readP95);
                    row.put("firstWindowWaitUs", Arrays.stream(w.writeWaits).map(ns -> ns / 1000).toArray());
                    row.put("firstWindowCallUs", Arrays.stream(calls).map(ns -> ns / 1000).toArray());
                }
                Arrays.sort(calls);
                row.put("writeCallP95Ms", percentile(calls, .95));
                row.put("writeCallMaxMs", percentile(calls, 1));
                row.put("writeWaitP95Ms", percentile(Arrays.stream(w.writeWaits).sorted().toArray(), .95));
            }
            row.put("finishedInWindow", w.finished);
            row.put("endPending", w.pending);
            row.put("startMs", startMs + i * windowSeconds * 1000L);
            if (pool != null) {
                row.put("peakActive", w.active);
                row.put("peakWaiters", w.waiters);
            } else {
                var byNode = new ArrayList<Object>();
                int offset = i * w.latencies.length;
                for (int n = 0; n < ports.length; n++) {
                    int target = n;
                    long[] latency = java.util.stream.IntStream.range(0, w.latencies.length)
                            .filter(slot -> node(offset + slot) == target && w.latencies[slot] > 0)
                            .mapToLong(slot -> w.latencies[slot]).sorted().toArray();
                    byNode.add(java.util.Map.of("ok", latency.length, "p95Ms", percentile(latency, .95)));
                }
                row.put("nodes", byNode);
            }
            row.put("endHeapMiB", w.heap);
            row.put("gcMs", w.gc);
            row.put("runQps", completed.get() / elapsed);
            row.put("runSeconds", elapsed);
            System.out.println("IAM_FILTER_LOAD " + json.writeValueAsString(row));
        }
        if (overloadedAt > 0 && errors == 0) {
            throw new AssertionError("持续过载，首次触发于第 " + overloadedAt + " 秒");
        }
        return errors;
    }

    private static void waitUntil(long target) {
        long delay;
        while ((delay = target - System.nanoTime()) > 0) LockSupport.parkNanos(delay);
    }

    private static double percentile(long[] values, double quantile) {
        return values.length == 0 ? -1 : values[(int) Math.ceil(values.length * quantile) - 1] / 1e6;
    }

    static long gcMillis() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(bean -> Math.max(0, bean.getCollectionTime())).sum();
    }

    private static final int READS_PER_WRITE = RATE / 5;

    /** 保留本窗口安排的读写，跨窗完成的请求仍属于原窗口。 */
    private static final class Window {
        final long[] latencies;
        final long[] dispatch;
        final long[] writes;
        final long[] writeWaits;
        final AtomicInteger failures = new AtomicInteger();
        volatile String failure;
        int rejected, finished, pending, active, waiters;
        long heap, gc;

        Window(int size, int writers) {
            latencies = new long[size];
            dispatch = new long[size];
            writes = new long[size / READS_PER_WRITE * writers];
            writeWaits = new long[writes.length];
        }
    }
}
