package com.ingot.cloud.iam.application.live;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

import com.alibaba.druid.pool.DruidDataSource;
import com.alibaba.druid.wall.WallConfig;
import com.alibaba.druid.wall.WallFilter;

/**
 * <p>独立 JVM 运行 HTTP 节点，共用父测试创建的临时 MySQL。控制管道关闭时退出。</p>
 * @author jy
 * @since 1.0.0
 */
final class GroupReadCluster implements AutoCloseable {
    private static final String READY = "IAM_FILTER_READY ";
    private static final String SAMPLE = "IAM_FILTER_POOL ";
    private final List<Process> children = new ArrayList<>();

    /** 只给当前读写实验的临时库设置参数。环境变量在镜像名之前，mysqld 参数在其后。 */
    static void configureDatabase(List<String> docker) {
        String image = docker.removeLast();
        option("MYSQL_ARENAS", Integer.MAX_VALUE, value -> docker.addAll(List.of("-e", "MALLOC_ARENA_MAX=" + value)));
        option("MYSQL_MMAP_THRESHOLD", Integer.MAX_VALUE,
                value -> docker.addAll(List.of("-e", "MALLOC_MMAP_THRESHOLD_=" + value)));
        docker.add(image);
        option("TABLE_CACHE_INSTANCES", 64, value -> docker.add("--table-open-cache-instances=" + value));
        option("TABLE_CACHE_SIZE", Integer.MAX_VALUE, value -> docker.add("--table-open-cache=" + value));
        if (Boolean.parseBoolean(System.getenv("IAM_GROUP_RW_LARGE_POOL"))) {
            docker.add("--innodb-buffer-pool-size=512M");
        }
    }

    private static void option(String key, int max, IntConsumer configure) {
        String value = System.getenv("IAM_GROUP_RW_" + key);
        if (value == null) return;
        int count = Integer.parseInt(value);
        if (count < 1 || count > max) throw new IllegalArgumentException(key + " 应在 1 到 " + max + " 之间");
        configure.accept(count);
    }

    int[] start(int count, String url, Path fixture) throws Exception {
        if (count < 1 || count > 4) throw new IllegalArgumentException("压测实例应为 1 到 4 个");
        var ports = new ArrayList<CompletableFuture<Integer>>();
        // 仅改变节点 JVM 对处理器数量的估算，便于对照同机多 JVM 的编译和 GC 开销，不影响发生器。
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx768m"));
        String processors = System.getenv("IAM_GROUP_NODE_PROCESSORS");
        if (processors != null) {
            int countHint = Integer.parseInt(processors);
            if (countHint < 1) throw new IllegalArgumentException("节点处理器数必须为正数");
            command.add("-XX:ActiveProcessorCount=" + countHint);
        }
        // 只在节点上对照首轮 JIT 竞争，发生器保留原分层编译策略。
        if (Boolean.parseBoolean(System.getenv("IAM_GROUP_NODE_C1"))) {
            command.add("-XX:TieredStopAtLevel=1");
        }
        // 仅对照 IAM 配置模板中的驱动缓存和会话参数，建库、校验及发生器不受影响。
        if (Boolean.parseBoolean(System.getenv("IAM_GROUP_NODE_JDBC"))) {
            url += "&useServerPrepStmts=false&cachePrepStmts=true&prepStmtCacheSize=250&prepStmtCacheSqlLimit=2048"
                    + "&cacheResultSetMetadata=true&cacheServerConfiguration=true&maintainTimeStats=false"
                    + "&useLocalSessionState=true&elideSetAutoCommits=true&socketTimeout=30000&connectTimeout=10000";
        }
        command.addAll(List.of("-cp", System.getProperty("iam.fixture.classpath"),
                GroupReadCluster.class.getName(), url, fixture.toString()));
        for (int n = 0; n < count; n++) {
            var args = new ArrayList<>(command);
            args.add(Integer.toString(n));
            var process = new ProcessBuilder(args).redirectErrorStream(true).start();
            children.add(process);
            var ready = new CompletableFuture<Integer>();
            ports.add(ready);
            Thread.ofVirtual().start(() -> relay(process, ready));
        }
        int[] result = new int[count];
        for (int i = 0; i < count; i++) result[i] = ports.get(i).get(90, TimeUnit.SECONDS);
        return result;
    }

    private static void relay(Process child, CompletableFuture<Integer> ready) {
        try (var reader = child.inputReader()) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith(READY)) ready.complete(Integer.parseInt(line.substring(READY.length())));
                if (line.startsWith(SAMPLE) || line.contains("Exception") || line.contains("Error")) {
                    System.out.println(line);
                }
            }
            ready.completeExceptionally(new IOException("压测节点提前退出"));
        } catch (Exception ex) {
            ready.completeExceptionally(ex);
        }
    }

    /** 先通知所有子进程，再等待资源释放。 */
    @Override
    public void close() {
        for (var child : children) {
            try {
                child.getOutputStream().close();
            } catch (IOException ignored) {
                child.destroy();
            }
        }
        for (var child : children) {
            try {
                if (!child.waitFor(10, TimeUnit.SECONDS)) child.destroyForcibly();
            } catch (InterruptedException ex) {
                child.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 仅由父夹具启动，不执行初始化或写入新测试数据。 */
    public static void main(String[] args) throws Exception {
        new TenantLiveMySqlHttpTest().serve(args[0], Path.of(args[1]), Integer.parseInt(args[2]));
    }

    static DruidDataSource druid(String url) throws java.sql.SQLException {
        var pool = new DruidDataSource();
        pool.setUrl(url);
        pool.setUsername("root");
        pool.setPassword("");
        pool.setInitialSize(5);
        pool.setMinIdle(5);
        pool.setMaxActive(50);
        pool.setMaxWait(5000);
        pool.setTestOnBorrow(false);
        pool.setTestOnReturn(false);
        pool.setTestWhileIdle(true);
        pool.setValidationQuery("SELECT 1");
        pool.setValidationQueryTimeout(3);
        pool.setRemoveAbandoned(true);
        pool.setRemoveAbandonedTimeout(300);
        pool.setConnectionProperties("druid.stat.mergeSql=false;druid.stat.slowSqlMillis=2000");
        pool.setFilters("stat");
        var wall = new WallFilter();
        var config = new WallConfig();
        config.setMultiStatementAllow(true);
        config.setNoneBaseStatementAllow(true);
        config.setCommentAllow(true);
        config.setSelectIntoAllow(false);
        config.setCreateTableAllow(false);
        config.setDropTableAllow(false);
        config.setAlterTableAllow(false);
        config.setTruncateAllow(false);
        wall.setConfig(config);
        pool.getProxyFilters().add(wall);
        return pool;
    }

    static void serve(int id, int port, IntSupplier active, IntSupplier waiting) throws IOException {
        var monitor = Thread.ofPlatform().daemon().start(() -> sample(id, active, waiting));
        System.out.println(READY + port);
        try {
            System.in.read();
        } finally {
            monitor.interrupt();
        }
    }

    private static void sample(int id, IntSupplier connected, IntSupplier waiting) {
        long gc = GroupReadLoad.gcMillis();
        while (!Thread.currentThread().isInterrupted()) {
            int active = 0, waiters = 0;
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!Thread.currentThread().isInterrupted() && System.nanoTime() < end) {
                active = Math.max(active, connected.getAsInt());
                waiters = Math.max(waiters, waiting.getAsInt());
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            var runtime = Runtime.getRuntime();
            long current = GroupReadLoad.gcMillis();
            long cpu = ProcessHandle.current().info().totalCpuDuration().map(java.time.Duration::toMillis).orElse(-1L);
            System.out.printf(SAMPLE + "node=%d time=%d active=%d waiters=%d heapMiB=%d gcMs=%d processors=%d cpuMs=%d%n",
                    id, System.currentTimeMillis(), active, waiters,
                    (runtime.totalMemory() - runtime.freeMemory()) >> 20, current - gc, runtime.availableProcessors(), cpu);
            gc = current;
        }
    }
}
