package com.ingot.cloud.iam.infrastructure.persistence;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.LongFunction;

import com.ingot.cloud.iam.infrastructure.persistence.entity.IamTenantMemberEntity;

/**
 * <p>分别限制有词和无词分页在途请求，共用大组 SQL 上限。仅在等待 SQL 许可期间允许同条件的两次检索合用一条语句。</p>
 * @author jy
 * @since 1.0.0
 */
final class FilteredGroupReads {
    private static final int WAIT_SECONDS = 5;
    private static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    private static final int COMPLETIONS_PER_STEP = 16;
    private static final int STARTUP_DIVISOR = 2;
    static final int MAX_FILTERED_READS = 12;
    private final Semaphore requests;
    private final Semaphore unsearched;
    private final int requestLimit;
    private int requestSlots;
    private int completed;
    private final Semaphore permits;
    private final Semaphore searches;
    private final Map<Search, Pending> waiting = new HashMap<>();

    /** 只有完成授权的全范围姓名检索可传入。使用原始参数精确比较，不折叠大小写或通配字符。 */
    record Search(long tenantId, long viewerId, long groupId, String name) { }

    /** 各请求分别绑定分页参数。 */
    record Slice(long offset, int size) { }

    /** 仅等待中的第一位登记在索引里。第二位加入或第一位获准执行时立即移除。 */
    private static final class Pending {
        private final CompletableFuture<List<IamTenantMemberEntity>> result = new CompletableFuture<>();
        private Slice second;
    }

    FilteredGroupReads(int concurrency, int total) {
        if (total < 1 || total > MAX_FILTERED_READS) {
            throw new IllegalArgumentException("ingot.iam.group-filter-concurrency must be between 1 and " + MAX_FILTERED_READS);
        }
        if (concurrency < 1 || concurrency > total) {
            throw new IllegalArgumentException("ingot.iam.group-search-concurrency must be between 1 and " + total);
        }
        permits = new Semaphore(total, true);
        searches = new Semaphore(concurrency, true);
        // 限制首次并发时同时展开的授权、连接和投影工作。稳定后额外留出同样多的准备或回显名额。
        requestSlots = Math.ceilDiv(total, STARTUP_DIVISOR);
        requestLimit = total + requestSlots;
        requests = new Semaphore(requestSlots, true);
        // 授权前还不知道是否受限。无词分页独立留出准备、回显余量，避免一次积压占满连接池。
        unsearched = new Semaphore(requestLimit, true);
    }

    /** 先排队再进入查询用例，不持有权限快照或连接。入口等待从 SQL 许可的总预算扣除。 */
    <T> T admit(String name, LongFunction<T> request) {
        Semaphore lane = name == null || name.isBlank() ? unsearched : requests;
        long start = System.nanoTime();
        acquire(lane, start + WAIT_NANOS);
        try {
            T result = request.apply(System.nanoTime() - start);
            if (lane == requests && lane.hasQueuedThreads()) grow();
            return result;
        } finally {
            lane.release();
        }
    }

    // 只按有积压时成功完成的请求扩容，不按到达量或启动时间放开；失败不推动扩容。
    private synchronized void grow() {
        if (requestSlots < requestLimit && ++completed == COMPLETIONS_PER_STEP) {
            completed = 0;
            requestSlots++;
            requests.release();
        }
    }

    List<IamTenantMemberEntity> execute(Search search, Slice page,
            Function<Slice, List<IamTenantMemberEntity>> query) {
        return execute(0, search, page, query);
    }

    List<IamTenantMemberEntity> execute(long waitedNanos, Search search, Slice page,
            Function<Slice, List<IamTenantMemberEntity>> query) {
        long deadline = System.nanoTime() + WAIT_NANOS - waitedNanos;
        if (search == null) return executeStatement(deadline, null, null, query);
        Pending pending = null;
        if (searches.availablePermits() == 0) {
            boolean second;
            synchronized (waiting) {
                pending = waiting.remove(search);
                second = pending != null;
                if (second) {
                    pending.second = page;
                } else {
                    pending = new Pending();
                    waiting.put(search, pending);
                }
            }
            if (second) return await(pending, deadline);
        }
        try {
            // 先等搜索许可，避免排队中的姓名搜索占用受限查询的额度。
            acquire(searches, deadline);
            try {
                return executeStatement(deadline, search, pending, query);
            } finally {
                searches.release();
            }
        } catch (RuntimeException | Error failure) {
            if (pending != null) {
                synchronized (waiting) {
                    waiting.remove(search, pending);
                }
                pending.result.completeExceptionally(failure);
            }
            throw failure;
        }
    }

    private List<IamTenantMemberEntity> executeStatement(long deadline, Search search, Pending pending,
            Function<Slice, List<IamTenantMemberEntity>> query) {
        acquire(permits, deadline);
        try {
            if (pending == null) return query.apply(null);
            synchronized (waiting) {
                waiting.remove(search, pending);
            }
            if (pending.second == null) return query.apply(null);
            var rows = query.apply(pending.second);
            var first = rows.stream().filter(row -> Integer.valueOf(1).equals(row.getPageSlot())).toList();
            var second = rows.stream().filter(row -> Integer.valueOf(2).equals(row.getPageSlot())).toList();
            if (first.isEmpty() || second.isEmpty() || first.size() + second.size() != rows.size()) {
                throw new IllegalStateException("大组分页结果缺少请求序号");
            }
            pending.result.complete(second);
            return first;
        } finally {
            permits.release();
        }
    }

    private static void acquire(Semaphore limit, long deadline) {
        try {
            if (!limit.tryAcquire(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                throw new IllegalStateException("等待大组成员过滤查询超时");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待大组成员过滤查询中断", interrupted);
        }
    }

    private static List<IamTenantMemberEntity> await(Pending pending, long deadline) {
        try {
            return pending.result.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待大组成员过滤查询中断", interrupted);
        } catch (ExecutionException | TimeoutException failure) {
            throw new IllegalStateException("成对分页查询失败", failure);
        }
    }
}
