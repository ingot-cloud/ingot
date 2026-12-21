package probe;

import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;

import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingStream;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;

import static net.bytebuddy.matcher.ElementMatchers.named;

/** 仅限 Linux 隔离诊断。只输出合成序号、固定事件名、线程别名所需的编号和耗时。 */
public final class TransitProbe {
    private static final Path SCHED = Path.of("/proc/thread-self/schedstat");
    private static PrintWriter log;
    private static RecordingStream events;

    private TransitProbe() {
    }

    static AgentBuilder install(AgentBuilder builder, String role) throws IOException {
        log = new PrintWriter(new BufferedWriter(new FileWriter("/tmp/transit.tsv")), true);
        events = new RecordingStream();
        for (String name : Set.of("Compilation", "GCPhasePause", "SafepointBegin", "SafepointEnd", "CPULoad")) {
            String type = "jdk." + name;
            var options = events.enable(type).withoutStackTrace();
            if (name.equals("CPULoad")) options.withPeriod(Duration.ofSeconds(1));
            else options.withThreshold(name.equals("Compilation") ? Duration.ofMillis(1) : Duration.ZERO);
            events.onEvent(type, e -> record(name, e));
        }
        events.startAsync();
        if (!role.equals("gateway")) return builder;
        return builder
                .type(named("reactor.netty.http.server.HttpServerOperations"))
                .transform((b, t, c, m, pd) -> b
                        .visit(Advice.to(Receive.class).on(named("onInboundNext")))
                        .visit(Advice.to(Reply.class).on(named("afterMarkSentHeaders"))))
                .type(named("reactor.netty.http.client.HttpClientOperations"))
                .transform((b, t, c, m, pd) -> b
                        .visit(Advice.to(Send.class).on(named("beforeMarkSentHeaders")))
                        .visit(Advice.to(Headers.class).on(named("onInboundNext"))));
    }

    private static void record(String type, RecordedEvent event) {
        long before = System.nanoTime();
        Instant wall = Instant.now();
        long after = System.nanoTime();
        long start = before + (after - before) / 2 - Duration.between(event.getStartTime(), wall).toNanos();
        long detail = switch (type) {
            case "Compilation" -> event.getInt("compileLevel");
            case "SafepointBegin", "SafepointEnd" -> event.getLong("safepointId");
            default -> 0;
        };
        log.println("vm " + type + " " + start + " " + event.getDuration().toNanos() + " " + detail
                + " " + (after - before));
    }

    /** Linux 调度统计只允许同一线程的两个采样点相减。失败时标记整次诊断不可用。 */
    public static void point(String id, String stage) {
        if (log == null || !ChainProbe.valid(id)) return;
        long at = System.nanoTime();
        try {
            String[] fields = Files.readString(SCHED).strip().split(" +");
            log.println(id + " " + stage + " " + at + " " + Thread.currentThread().threadId() + " "
                    + Long.parseLong(fields[0]) + " " + Long.parseLong(fields[1]) + " " + (System.nanoTime() - at));
        } catch (IOException | RuntimeException error) {
            log.println("invalid");
        }
    }

    /** Boot 类加载器隔离 Netty 类型。仅访问实验序号，未标记的请求不生成事件。 */
    public static String sequence(Object headers) throws Exception {
        Method get = headers.getClass().getMethod("get", String.class);
        get.setAccessible(true);
        return (String) get.invoke(headers, ChainProbe.HEADER);
    }

    /** 两个业务 GET 共享 IAM，网关向 Auth 的 BFF 命令为 POST。 */
    public static void client(Object operation, String event) throws Exception {
        String id = sequence(ChainProbe.read(operation, "requestHeaders"));
        if (!ChainProbe.valid(id)) return;
        String method = ChainProbe.read(operation, "method").toString();
        if (method.equals("GET")) point(id, "iam" + event);
        else if (method.equals("POST")) point(id, "bff" + event);
        else log.println("invalid");
    }

    /** 使用消息自身的类加载器，不向应用添加依赖。 */
    public static boolean matches(Object message, String type) throws ClassNotFoundException {
        return Class.forName("io.netty.handler.codec.http." + type, false,
                message.getClass().getClassLoader()).isInstance(message);
    }

    public static class Receive {
        @Advice.OnMethodEnter
        public static void start(@Advice.Argument(1) Object message) throws Exception {
            if (matches(message, "HttpRequest")) {
                point(sequence(ChainProbe.read(message, "headers")), "ingress");
            }
        }
    }

    public static class Reply {
        @Advice.OnMethodEnter
        public static void start(@Advice.This Object operation) throws Exception {
            point(sequence(ChainProbe.read(operation, "requestHeaders")), "reply");
        }
    }

    public static class Send {
        @Advice.OnMethodEnter
        public static void start(@Advice.This Object operation) throws Exception {
            client(operation, "Send");
        }
    }

    public static class Headers {
        @Advice.OnMethodEnter
        public static void start(@Advice.This Object operation, @Advice.Argument(1) Object message) throws Exception {
            if (matches(message, "HttpResponse")) client(operation, "Headers");
        }
    }
}
