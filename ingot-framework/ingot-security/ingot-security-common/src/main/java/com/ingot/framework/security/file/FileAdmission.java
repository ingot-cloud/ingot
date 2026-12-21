package com.ingot.framework.security.file;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.*;
import com.ingot.framework.commons.model.bff.FileWork;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import jakarta.servlet.*;
import jakarta.servlet.http.*;

/** 在业务认证、事务和缓存之前约束受信文件通道。无应用层等待队列。 */
public final class FileAdmission {
    private final Semaphore slots;
    private final int limit;
    private final AtomicInteger peak = new AtomicInteger();
    private final LongAdder accepted = new LongAdder(), rejected = new LongAdder(),
            aborted = new LongAdder(), expired = new LongAdder(),
            completed = new LongAdder(), nanos = new LongAdder();

    public FileAdmission(int limit) {
        if (limit < 1 || limit > 128) throw new IllegalArgumentException("Invalid file concurrency");
        slots = new Semaphore(limit);
        this.limit = limit;
    }

    /** 每个服务只有一个文件接收池。只记录聚合值，不使用请求标识和路径作为标签。 */
    @Autowired(required = false)
    void register(MeterRegistry meters) {
        String name = "ingot.file.receiver.";
        meters.gauge(name + "active", this, gate -> gate.limit - gate.slots.availablePermits());
        meters.gauge(name + "peak", peak);
        FunctionCounter.builder(name + "accepted", accepted, LongAdder::sum).register(meters);
        FunctionCounter.builder(name + "rejected", rejected, LongAdder::sum).register(meters);
        FunctionCounter.builder(name + "aborted", aborted, LongAdder::sum).register(meters);
        FunctionCounter.builder(name + "expired", expired, LongAdder::sum).register(meters);
        FunctionTimer.builder(name + "execution", this, gate -> gate.completed.sum(),
                gate -> gate.nanos.sum(), java.util.concurrent.TimeUnit.NANOSECONDS).register(meters);
    }

    public record Usage(int active, int peak, long accepted, long rejected, long aborted, long executionNanos) {}

    public Usage usage() {
        return new Usage(limit - slots.availablePermits(), peak.get(), accepted.sum(),
                rejected.sum(), aborted.sum(), nanos.sum());
    }

    public void run(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws java.io.IOException, ServletException {
        long now = System.currentTimeMillis();
        long end = now + 1500;
        String value = request.getHeader(FileWork.DEADLINE);
        if (value != null) {
            if (!value.matches("[0-9]{13}")) { response.setStatus(400); return; }
            end = Math.min(end, Long.parseLong(value));
        }
        if (end <= now) { expired.increment(); response.setStatus(503); return; }
        if (!slots.tryAcquire()) {
            rejected.increment();
            response.setHeader("Retry-After", "2");
            response.setHeader("X-FC-Error", "FileThrottled");
            response.setStatus(429);
            return;
        }
        accepted.increment();
        peak.accumulateAndGet(limit - slots.availablePermits(), Math::max);
        long start = System.nanoTime();
        try (var work = new FileWork(end)) {
            chain.doFilter(request, response);
            if (FileWork.remaining(1500)==0) {
                expired.increment();
                if (!response.isCommitted()) {
                    response.reset();
                    response.setStatus(503);
                }
            }
        } catch (java.io.IOException | ServletException | RuntimeException failure) {
            aborted.increment();
            throw failure;
        } finally {
            nanos.add(System.nanoTime() - start);
            completed.increment();
            slots.release();
        }
    }
}
