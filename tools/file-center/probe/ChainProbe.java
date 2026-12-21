package probe;

import java.io.*;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

import static net.bytebuddy.matcher.ElementMatchers.*;

/** 仅供隔离实验。关联序号来自入口，禁止记录 URL、请求、令牌、SQL 与结果。 */
public final class ChainProbe {
    public static final String HEADER = "X-Fc-Lab-Seq";
    public static final ThreadLocal<String> token = new ThreadLocal<>();
    public static final Map<Object, String> pending = Collections.synchronizedMap(new IdentityHashMap<>());
    public static final Map<Object, Long> submitted = new ConcurrentHashMap<>();
    public static final ThreadLocal<Long> dispatch = new ThreadLocal<>();
    public static final ThreadLocal<Sample> current = new ThreadLocal<>();
    public static final ThreadMXBean cpu = ManagementFactory.getThreadMXBean();
    public static PrintWriter log;

    private static AgentBuilder hook(AgentBuilder base, String type,
                                     ElementMatcher<? super MethodDescription> match, Class<?> code) {
        return base.type(named(type)).transform((b, t, c, module, pd) -> b.visit(Advice.to(code).on(match)));
    }

    public static void premain(String role, Instrumentation agent) throws IOException {
        log = new PrintWriter(new BufferedWriter(new FileWriter("/tmp/chain.tsv")), true);
        AgentBuilder b = new AgentBuilder.Default().disableClassFormatChanges()
                .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly());
        if (!Set.of("gateway", "auth", "iam").contains(role)) throw new IllegalArgumentException();
        if (role.equals("gateway")) {
            String prefix = "com.ingot.cloud.gateway.filter.";
            b = hook(b, prefix+"SessionTokenRelayFilter", named("decide"), Relay.class);
            String auth = prefix+"auth.internal.ReactiveSessionAuthority";
            b = hook(b, auth, named("post"), Capture.class);
            b = hook(b, "org.springframework.web.reactive.function.client.DefaultWebClient$DefaultRequestBodyUriSpec",
                    named("bodyValue").and(takesArguments(1)).and(not(isBridge())), Send.class);
        } else {
            b = hook(b, "org.apache.tomcat.util.threads.ThreadPoolExecutor", named("execute"), Submit.class);
            b = hook(b, "org.apache.tomcat.util.net.SocketProcessorBase", named("run"), Begin.class);
            b = hook(b, "org.apache.catalina.connector.CoyoteAdapter", named("service"), Service.class);
            b = hook(b, "com.alibaba.druid.pool.DruidDataSource",
                    named("getConnection").and(takesArguments(long.class)), Borrow.class);
            b = hook(b, "com.mysql.cj.NativeSession", named("execSQL"), Sql.class);
            b = hook(b, "org.springframework.data.redis.connection.lettuce.LettuceConnection",
                    named("await"), Redis.class);
            b = hook(b, "com.mysql.cj.protocol.a.NativeProtocol", named("getQueryComment"), Prepared.class);
            if (role.equals("auth")) {
                b = hook(b,"com.ingot.cloud.auth.ledger.LedgerAuthorizations",
                        named("resolveAccessToken").and(takesArguments(2)), Lookup.class);
            }
            if (role.equals("iam")) {
                b = hook(b, "org.springframework.web.client.DefaultRestClient$DefaultRequestBodyUriSpec",
                        named("body").and(takesArguments(Object.class)).and(not(isBridge())), Send.class);
            }
        }
        if (Boolean.getBoolean("fc3.transit")) b = TransitProbe.install(b, role);
        b.installOn(agent);
    }

    // 应用类型由 Boot 类加载器提供。只读取探针所需的元数据。
    public static Object read(Object obj, String name, String... param) throws Exception {
        Method m = param.length == 0 ? obj.getClass().getMethod(name)
                : obj.getClass().getMethod(name, String.class);
        m.setAccessible(true);
        return m.invoke(obj, (Object[]) param);
    }
    public static boolean valid(String id) {
        return id != null && id.matches("[0-9a-f]{32}");
    }
    public static class Relay {
        @Advice.OnMethodEnter
        public static void start(@Advice.Argument(2) Object request) throws Exception {
            String id = (String)read(read(request,"getHeaders"),"getFirst",HEADER);
            if (valid(id)) {
                token.set(id);
                log.println(id+" "+System.nanoTime());
            }
        }
        @Advice.OnMethodExit(onThrowable=Throwable.class)
        public static void end() { token.remove(); }
    }
    public static class Capture {
        @Advice.OnMethodEnter
        public static void start(@Advice.Argument(1) Object command) {
            if (token.get()!=null) pending.put(command,token.get());
        }
    }
    public static class Send {
        @Advice.OnMethodEnter
        public static void start(@Advice.This Object req, @Advice.Argument(0) Object body) throws Exception {
            // Reactor 订阅可以换线程。按同一命令对象交接，不依赖编译器生成的 lambda 名称。
            String id = pending.remove(body);
            if (id==null) id=token.get();
            if (id != null) {
                Method m = req.getClass().getMethod("header",String.class,String[].class);
                m.setAccessible(true);
                m.invoke(req, HEADER, new String[]{id});
            }
        }
    }

    public static class Submit {
        @Advice.OnMethodEnter
        public static void start(@Advice.Argument(0) Runnable task) {
            if (task.getClass().getName().endsWith("$SocketProcessor")) submitted.put(task,System.nanoTime());
        }
    }
    public static class Begin {
        @Advice.OnMethodEnter
        public static void start(@Advice.This Object task) {
            long now = System.nanoTime();
            Long before = submitted.remove(task);
            dispatch.set(before == null ? -1 : now-before);
        }
        @Advice.OnMethodExit(onThrowable=Throwable.class)
        public static void end() { dispatch.remove(); }
    }

    public static final class Sample {
        public final long start=System.nanoTime(), cpuStart=cpu.getCurrentThreadCpuTime();
        public final String kind;
        public long borrow, redis, sql, lookup;
        public int nb, nr, ns;
        public final StringBuilder queries = new StringBuilder();
        public Sample(String kind) { this.kind=kind; }
    }

    public static class Service {
        @Advice.OnMethodEnter
        public static void start(@Advice.Argument(0) Object req) throws Exception {
            String id = (String)read(req,"getHeader",HEADER);
            if (!valid(id)) return;
            String path = read(req,"requestURI").toString();
            String kind = path.equals("/v1/tenant/members") ? "members"
                    : path.equals("/v1/me/bootstrap") ? "bootstrap"
                    : path.equals("/inner/session-authority/bff-command") ? "bff"
                    : path.equals("/inner/session-authority/access") ? "access" : null;
            if (kind!=null) {
                token.set(id);
                current.set(new Sample(kind));
                TransitProbe.point(id, kind+"Start");
            }
        }
        @Advice.OnMethodExit(onThrowable=Throwable.class)
        public static void end(@Advice.Argument(1) Object response) throws Exception {
            Sample s = current.get();
            if (s==null) return;
            long elapsed=System.nanoTime()-s.start, used=cpu.getCurrentThreadCpuTime()-s.cpuStart;
            current.remove();
            String id=token.get();
            TransitProbe.point(id, s.kind+"End");
            token.remove();
            log.println(id+" "+s.kind+" "+s.start+" "+read(response,"getStatus")+" "+dispatch.get()+" "
                    +elapsed+" "+used+" "+s.nb+" "+s.borrow+" "+s.ns+" "+s.sql+" "+s.nr+" "+s.redis+" "+s.lookup+" "+s.queries);
        }
    }
    public static class Borrow {
        @Advice.OnMethodEnter
        public static long start() { return current.get()==null ? 0 : System.nanoTime(); }
        @Advice.OnMethodExit(onThrowable=Throwable.class)
        public static void end(@Advice.Enter long start) {
            if (start!=0) {
                Sample s=current.get(); s.nb++; s.borrow+=System.nanoTime()-start;
            }
        }
    }
    public static class Lookup {
        @Advice.OnMethodEnter
        public static long start() { return current.get()==null ? 0 : System.nanoTime(); }
        @Advice.OnMethodExit(onThrowable=Throwable.class)
        public static void end(@Advice.Enter long start) {
            if (start!=0) current.get().lookup+=System.nanoTime()-start;
        }
    }

    // 本地 Connector/J 的客户端预编译与普通语句走不同的构包路径。
    public static String marker(Sample s) {
        return "fc"+token.get()+":"+s.kind.substring(0,2)+":"+s.ns;
    }
    public static class Prepared {
        @Advice.OnMethodExit
        public static void end(@Advice.Return(readOnly=false) String comment) {
            Sample s=current.get();
            if (s!=null && comment==null) comment=marker(s);
        }
    }
    public static class Sql {
        @Advice.OnMethodEnter
        public static long start(@Advice.Argument(value=1, readOnly=false) String sql) {
            Sample s=current.get();
            if (s==null) return 0;
            if (sql!=null) sql="/* "+marker(s)+" */ "+sql;
            return System.nanoTime();
        }
        @Advice.OnMethodExit(onThrowable=Throwable.class)
        public static void end(@Advice.This Object session, @Advice.Enter long start) throws Exception {
            if (start!=0) {
                long duration=System.nanoTime()-start;
                Sample s=current.get(); s.ns++; s.sql+=duration;
                s.queries.append(read(session,"getThreadId")).append(':').append(start-s.start)
                        .append(':').append(duration).append(',');
            }
        }
    }
    public static class Redis {
        @Advice.OnMethodEnter
        public static long start() { return current.get()==null ? 0 : System.nanoTime(); }
        @Advice.OnMethodExit(onThrowable=Throwable.class)
        public static void end(@Advice.Enter long start) {
            if (start!=0) {
                Sample s=current.get(); s.nr++; s.redis+=System.nanoTime()-start;
            }
        }
    }
}
