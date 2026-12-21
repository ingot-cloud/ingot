package probe;

import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import static net.bytebuddy.matcher.ElementMatchers.*;

/** 独占 Linux 测试容器的接收端计时。仅输出固定路由分类及时间，禁止用于交付镜像。 */
public final class ReceiverProbe {
    private static final Path SCHED = Path.of("/proc/thread-self/schedstat");
    private static final Map<Runnable, Long> READY = new ConcurrentHashMap<>();
    private static final ThreadLocal<Long> QUEUE = new ThreadLocal<>();
    private static final ThreadLocal<Span> ACTIVE = new ThreadLocal<>();
    private static BufferedWriter output;
    private static boolean database;

    /** 安装 Tomcat 和连接池计时钩子。没有显式测试标志时拒绝挂载。 */
    public static void premain(String mode, Instrumentation instrumentation) throws IOException {
        database = "isolated-jdbc".equals(mode);
        if ((!database && !"isolated".equals(mode)) || !Files.isReadable(SCHED)) throw new IllegalArgumentException();
        output = Files.newBufferedWriter(Path.of("/tmp/receiver.tsv"), StandardOpenOption.CREATE_NEW);
        Thread.ofPlatform().daemon().name("receiver-flush").start(() -> {
            try {
                while (true) {
                    Thread.sleep(500);
                    output.flush();
                }
            } catch (IOException | InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        AgentBuilder builder = new AgentBuilder.Default()
                .disableClassFormatChanges()
                .type(named("org.apache.tomcat.util.threads.ThreadPoolExecutor"))
                .transform((b, t, loader, module, domain) -> b
                        .visit(Advice.to(Submit.class).on(named("execute").and(takesArguments(Runnable.class))))
                        .visit(Advice.to(Begin.class).on(named("beforeExecute")))
                        .visit(Advice.to(End.class).on(named("afterExecute"))))
                .type(named("org.apache.catalina.connector.CoyoteAdapter"))
                .transform((b, t, loader, module, domain) -> b.visit(Advice.to(Service.class).on(named("service"))))
                .type(named("com.zaxxer.hikari.HikariDataSource").or(named("com.alibaba.druid.pool.DruidDataSource")))
                .transform((b, t, loader, module, domain) -> b.visit(Advice.to(Borrow.class)
                        .on(named("getConnection").and(takesArguments(0)).and(not(isBridge())))));
        if (database) {
            builder = builder
                    .type(named("com.mysql.cj.NativeSession"))
                    .transform((b, t, loader, module, domain) -> b.visit(Advice.to(Sql.class).on(named("execSQL"))))
                    .type(named("com.ingot.cloud.auth.ledger.LedgerAuthorizations"))
                    .transform((b, t, loader, module, domain) -> b.visit(Advice.to(Lookup.class)
                            .on(named("resolveAccessToken").and(takesArguments(String.class, String.class)))));
        }
        builder.installOn(instrumentation);
    }

    /** 等待计时从提交时开始，包括唤醒和工作线程第一次获得 CPU 的时间。 */
    public static void submit(Runnable job) {
        if (READY.size() < 4096) READY.put(job, System.nanoTime());
    }

    /** 未取到提交点时保留缺失标记，禁止按零等待处理。 */
    public static void begin(Runnable job) {
        Long sent = READY.remove(job);
        QUEUE.set(sent == null ? -1L : System.nanoTime() - sent);
    }

    /** 释放当前调度及异常提交的记录。 */
    public static void clear(Runnable job) {
        if (job == null) QUEUE.remove();
        else READY.remove(job);
    }

    /** 单次同步处理，连接借用耗时只统计当前线程。 */
    private static final class Span {
        long start, wall, cpu, delay, borrow, calls, queue;
        long driver, statements, lookup, resolutions;
        String category;
    }

    private static long[] scheduler() throws IOException {
        String[] n = Files.readString(SCHED).strip().split(" ");
        return new long[]{Long.parseLong(n[0]), Long.parseLong(n[1])};
    }

    /** 仅分类固定路由，路径及其他请求内容不进入输出。 */
    public static void enter(Object request) throws ReflectiveOperationException, IOException {
        ACTIVE.remove();
        String category = switch (request.getClass().getMethod("requestURI").invoke(request).toString()) {
            case "/inner/session-authority/access" -> "access";
            case "/inner/session-authority/bff-command" -> "bff";
            case "/inner/session-authority/file-session" -> "session";
            case "/inner/file/v1/access/batch" -> "batch";
            case "/v1/tenant/members" -> "members";
            case "/v1/me/bootstrap" -> "bootstrap";
            default -> null;
        };
        if (category == null) return;
        String thread = Thread.currentThread().getName();
        Span span = new Span();
        span.category = (thread.contains("-19605-") || thread.contains("-19628-") ? "file." : "business.") + category;
        Long queue = QUEUE.get();
        span.queue = queue == null ? -1 : queue;
        long[] stats = scheduler();
        span.cpu = stats[0];
        span.delay = stats[1];
        span.wall = System.currentTimeMillis();
        span.start = System.nanoTime();
        ACTIVE.set(span);
    }

    /** 连接池返回前的总耗时，包含驱动及连接校验开销。 */
    public static void borrowed(long start) {
        Span span = ACTIVE.get();
        if (span != null) {
            span.borrow += System.nanoTime() - start;
            span.calls++;
        }
    }

    /** 单行写入，无请求标识、线程名、凭据或 SQL。 */
    public static void exit() throws IOException {
        Span s = ACTIVE.get();
        ACTIVE.remove();
        if (s == null) return;
        long elapsed = System.nanoTime() - s.start;
        long[] stats = scheduler();
        output.write(s.wall + "\t" + s.category + "\t" + s.queue + "\t" + elapsed + "\t"
                + (stats[0] - s.cpu) + "\t" + (stats[1] - s.delay) + "\t" + s.borrow + "\t" + s.calls
                + (database ? "\t" + s.driver + "\t" + s.statements + "\t" + s.lookup + "\t" + s.resolutions : "") + "\n");
    }

    /** 计入首次调度，拒绝时撤销。 */
    public static class Submit {
        /** 保存任务提交时间。 */
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(@Advice.Argument(0) Runnable task) { submit(task); }

        /** 提交失败时移除任务，避免残留。 */
        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void after(@Advice.Argument(0) Runnable task, @Advice.Thrown Throwable error) {
            if (error != null) clear(task);
        }
    }

    /** 进入工作线程。 */
    public static class Begin {
        /** 把对应等待时间绑定到本次任务。 */
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(@Advice.Argument(1) Runnable task) { begin(task); }
    }

    /** 离开工作线程。 */
    public static class End {
        /** 清除工作线程的上一个等待时间。 */
        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void after() { clear(null); }
    }

    /** 包含请求校验、控制器及响应写入。 */
    public static class Service {
        /** 只跟踪固定路由上的同步请求。 */
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(@Advice.Argument(0) Object request) throws Exception { enter(request); }

        /** 异常结束也记录处理时长，是否成功由独立压测核验。 */
        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void after() throws IOException { exit(); }
    }

    /** 独立记录驱动与在线查询的墙钟，两者重叠，不作相加。 */
    public static void timed(long start, boolean driver) {
        Span span = ACTIVE.get();
        if (span == null) return;
        long duration = System.nanoTime() - start;
        if (driver) {
            span.driver += duration;
            span.statements++;
        } else {
            span.lookup += duration;
            span.resolutions++;
        }
    }

    /** 仅记录命令时长，不读取 SQL、连接信息或参数。 */
    public static class Sql {
        /** 驱动发送命令前。 */
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static long before() { return System.nanoTime(); }

        /** 包含收取结果及线程等待。 */
        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void after(@Advice.Enter long start) { timed(start, true); }
    }

    /** 观察在线凭据到当前有效身份的解析。 */
    public static class Lookup {
        /** 读取权威事实前。 */
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static long before() { return System.nanoTime(); }

        /** 覆盖拒绝和异常。 */
        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void after(@Advice.Enter long start) { timed(start, false); }
    }

    /** 连接池调用计时。 */
    public static class Borrow {
        /** 单独记录本次连接借用的起点。 */
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static long before() { return System.nanoTime(); }

        /** 成功和异常均计入连接池耗时。 */
        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void after(@Advice.Enter long start) { borrowed(start); }
    }
}
