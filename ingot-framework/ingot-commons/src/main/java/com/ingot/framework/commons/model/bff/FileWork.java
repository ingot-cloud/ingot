package com.ingot.framework.commons.model.bff;

import java.io.IOException;
import java.net.http.*;
import java.util.concurrent.*;

/** 文件请求的同步调用域。仅由已验证的内部入口建立，不从浏览器头选择资源池。 */
public final class FileWork implements AutoCloseable {
    public static final String DEADLINE = "X-FC-Deadline";
    private static final ThreadLocal<FileWork> CURRENT = new ThreadLocal<>();
    private final long deadline;
    private final FileWork parent;
    private boolean throttled;

    public FileWork(long end) {
        parent = CURRENT.get();
        deadline = parent == null ? end : Math.min(parent.deadline, end);
        CURRENT.set(this);
    }

    public static boolean active() { return CURRENT.get() != null; }

    /** 只由受信 Auth 或 IAM 专用连接上的显式准入拒绝设置。 */
    public static void markThrottled() {
        FileWork work = CURRENT.get();
        if (work != null) work.throttled = true;
    }

    public static boolean throttled() { return active() && CURRENT.get().throttled; }

    public static long remaining(long limit) {
        FileWork work = CURRENT.get();
        return work == null ? limit : Math.max(0, Math.min(limit, work.deadline - System.currentTimeMillis()));
    }

    /** 限制整个响应而非只等响应头。取消后由 JDK 终止实际 HTTP 交换。 */
    public static HttpResponse<byte[]> send(HttpClient client, HttpRequest.Builder builder, long limit)
            throws IOException, InterruptedException {
        long remaining = remaining(limit);
        if (remaining <= 0) throw new HttpTimeoutException("File request expired");
        var request = builder.setHeader(DEADLINE, Long.toString(System.currentTimeMillis() + remaining))
                .timeout(java.time.Duration.ofMillis(remaining)).build();
        var future = client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            return future.get(remaining, TimeUnit.MILLISECONDS);
        } catch (TimeoutException expired) {
            throw new HttpTimeoutException("File response expired");
        } catch (ExecutionException failed) {
            throw new IOException("File transport unavailable", failed.getCause());
        } finally {
            if (!future.isDone()) future.cancel(true);
        }
    }

    @Override public void close() {
        if (parent == null) CURRENT.remove();
        else CURRENT.set(parent);
    }
}
