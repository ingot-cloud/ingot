package com.ingot.cloud.iam.infrastructure.persistence;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.ingot.cloud.iam.infrastructure.persistence.FilteredGroupReads.Search;
import com.ingot.cloud.iam.infrastructure.persistence.FilteredGroupReads.Slice;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamTenantMemberEntity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证只合并同时等待的同一查看人检索，失败和中断不得污染后续查询。</p>
 * @author jy
 * @since 1.0.0
 */
class FilteredGroupReadsTest {
    private static final Search KEY = new Search(1, 10, 30, "Member");
    private static final Slice PAGE = new Slice(20, 2);
    private final FilteredGroupReads reads = new FilteredGroupReads(1, 2);

    @Test
    void waitsBeforeLoadingPermissionsWithoutBlockingBlankSearches() throws Exception {
        var release = new CountDownLatch(1);
        var holder = waiting(() -> reads.admit("A", elapsed -> hold(release)));
        var permitted = new java.util.concurrent.atomic.AtomicBoolean(true);
        var later = waiting(() -> reads.admit("B", elapsed -> {
            assertTrue(elapsed > 0);
            return permitted.get();
        }));
        try {
            assertTrue(reads.<Boolean>admit(null, elapsed -> elapsed >= 0));
            assertTrue(reads.<Boolean>admit("  ", elapsed -> elapsed >= 0));
            var cancelled = new FutureTask<>(() -> {
                Thread.currentThread().interrupt();
                assertThrows(IllegalStateException.class, () -> reads.admit("C", elapsed -> fail()));
                return Thread.currentThread().isInterrupted();
            });
            Thread.startVirtualThread(cancelled);
            assertTrue(cancelled.get(2, TimeUnit.SECONDS));
            permitted.set(false);
        } finally {
            release.countDown();
        }
        holder.get();
        assertFalse(later.get());
        assertThrows(IllegalArgumentException.class, () -> reads.admit("D", elapsed -> {
            throw new IllegalArgumentException("模拟权限拒绝");
        }));
        assertEquals("ok", reads.admit("E", elapsed -> "ok"));
    }

    @Test
    void blankPagesShareTheirOwnBoundAndDeductTheQueueWait() throws Exception {
        var gate = new FilteredGroupReads(1, 1);
        var release = new CountDownLatch(1);
        var first = waiting(() -> gate.admit(null, elapsed -> hold(release)));
        var second = waiting(() -> gate.admit(" ", elapsed -> hold(release)));
        var queued = waiting(() -> gate.admit(null, elapsed -> elapsed));
        try {
            assertTrue(gate.<Boolean>admit("A", elapsed -> true));
        } finally {
            release.countDown();
        }
        first.get();
        second.get();
        assertTrue(queued.get() > 0);
    }

    @Test
    void growsOnlyAfterSuccessfulBackloggedSearchesAndCapsConcurrency() throws Exception {
        assertAdmissionLimit(1, 1, 2);
        assertAdmissionLimit(3, 2, 5);
    }

    private static void assertAdmissionLimit(int statements, int initial, int maximum) throws Exception {
        var gate = new FilteredGroupReads(statements, statements);
        var start = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var running = new CountDownLatch(maximum);
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var jobs = new java.util.ArrayList<FutureTask<Boolean>>();
        for (int i = 0; i < initial; i++) jobs.add(waiting(() -> gate.admit("A", elapsed -> hold(start))));
        // 排足四轮，旧的三条 SQL 搭配六个请求的上限也会被触及。
        for (int i = 0; i < 64; i++) jobs.add(waiting(() -> gate.admit("B", elapsed -> true)));
        for (int i = 0; i < maximum + 2; i++) {
            jobs.add(waiting(() -> gate.admit("C", elapsed -> {
                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                running.countDown();
                try {
                    return hold(release);
                } finally {
                    active.decrementAndGet();
                }
            })));
        }
        start.countDown();
        try {
            assertTrue(running.await(2, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        for (var job : jobs) assertTrue(job.get());
        assertEquals(maximum, peak.get());
    }

    @Test
    void statementCannotStartWithASecondWaitBudget() throws Exception {
        var release = new CountDownLatch(1);
        var busy = waiting(() -> reads.execute(KEY, PAGE, next -> {
            hold(release);
            return List.of();
        }));
        try {
            assertThrows(IllegalStateException.class,
                    () -> reads.execute(TimeUnit.SECONDS.toNanos(5), KEY, PAGE, next -> fail()));
        } finally {
            release.countDown();
        }
        busy.get();
        assertTrue(reads.execute(KEY, PAGE, next -> List.of()).isEmpty());
    }

    private static boolean hold(CountDownLatch latch) {
        try {
            assertTrue(latch.await(4, TimeUnit.SECONDS));
            return true;
        } catch (InterruptedException ex) {
            throw new AssertionError(ex);
        }
    }

    @Test
    void isolatesViewerTenantGroupAndExactTextBeforeStartingSql() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new FilteredGroupReads(0, 1));
        var blocked = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var firstRow = row(1);
        var secondRow = row(2);
        var first = waiting(() -> reads.execute(KEY, PAGE, next -> {
            assertNull(next);
            calls.incrementAndGet();
            try {
                assertTrue(blocked.await(4, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                throw new AssertionError(ex);
            }
            return List.of();
        }));
        var requested = new Slice(80, 1);
        var leader = waiting(() -> reads.execute(KEY, PAGE, next -> {
            assertEquals(requested, next);
            calls.incrementAndGet();
            return List.of(firstRow, secondRow);
        }));
        var others = new java.util.ArrayList<FutureTask<List<IamTenantMemberEntity>>>();
        for (var other : List.of(new Search(2, 10, 30, "Member"), new Search(1, 11, 30, "Member"),
                new Search(1, 10, 31, "Member"), new Search(1, 10, 30, "member"))) {
            others.add(waiting(() -> reads.execute(other, PAGE, next -> {
                assertNull(next);
                calls.incrementAndGet();
                return List.of();
            })));
        }
        var follower = waiting(() -> reads.execute(KEY, requested, next -> fail("第二页不能重复执行")));
        blocked.countDown();
        first.get();
        assertEquals(List.of(firstRow), leader.get());
        assertEquals(List.of(secondRow), follower.get());
        for (var other : others) assertTrue(other.get().isEmpty());
        assertEquals(6, calls.get());
    }

    @Test
    void fullSearchSaturationDoesNotBlockAnIndependentReadOrLeakAfterInterrupt() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new FilteredGroupReads(4, 3));
        assertThrows(IllegalArgumentException.class, () -> new FilteredGroupReads(1, 0));
        assertThrows(IllegalArgumentException.class, () -> new FilteredGroupReads(1, 13));
        var release = new CountDownLatch(1);
        var held = waiting(() -> reads.execute(KEY, PAGE, unused -> {
            try {
                assertTrue(release.await(4, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                throw new AssertionError(ex);
            }
            return List.of();
        }));
        try {
            assertTrue(reads.execute(null, PAGE, next -> List.of()).isEmpty());
            var interrupted = new FutureTask<>(() -> {
                Thread.currentThread().interrupt();
                assertThrows(IllegalStateException.class, () -> reads.execute(KEY, PAGE, next -> fail()));
                return Thread.currentThread().isInterrupted();
            });
            Thread.startVirtualThread(interrupted);
            assertTrue(interrupted.get(2, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        held.get();
        assertTrue(reads.execute(KEY, PAGE, next -> List.of()).isEmpty());
    }

    @Test
    void queryFailureWakesBothAndReleasesThePermit() throws Exception {
        var release = new CountDownLatch(1);
        var running = waiting(() -> reads.execute(KEY, PAGE, next -> {
            try {
                assertTrue(release.await(4, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                throw new AssertionError(ex);
            }
            return List.of();
        }));
        var leader = waiting(() -> reads.execute(KEY, PAGE, next -> {
            assertNotNull(next);
            throw new IllegalArgumentException("模拟失败");
        }));
        var follower = waiting(() -> reads.execute(KEY, PAGE, next -> fail("不可复用失败结果")));
        release.countDown();
        running.get();
        assertInstanceOf(IllegalArgumentException.class, assertThrows(ExecutionException.class, leader::get).getCause());
        assertInstanceOf(IllegalStateException.class, assertThrows(ExecutionException.class, follower::get).getCause());
        var row = row(1);
        assertEquals(List.of(row), reads.execute(KEY, PAGE, next -> {
            assertNull(next);
            return List.of(row);
        }));
    }

    private static IamTenantMemberEntity row(int slot) {
        var row = new IamTenantMemberEntity();
        row.setPageSlot(slot);
        return row;
    }

    private static <T> FutureTask<T> waiting(Callable<T> call) throws InterruptedException {
        var task = new FutureTask<>(call);
        var thread = Thread.ofPlatform().daemon().start(task);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (thread.getState() != Thread.State.TIMED_WAITING) {
            assertFalse(task.isDone(), "预期请求阻塞在许可或成对结果上");
            assertTrue(System.nanoTime() < deadline, "请求未进入等待");
            Thread.sleep(1);
        }
        return task;
    }
}
