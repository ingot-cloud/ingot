package probe;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/**
 * 将本机 JFR 样本按压测窗口和最近的已知组件汇总。原始栈、类名和线程标识不出实验目录。
 * 同一栈只计一次，执行采样次数与抽样分配权重分别统计，均不充当 CPU 时间。
 */
public final class CpuSamples {
    private static final List<String> ROLES = List.of("gateway", "auth", "iam", "auth-file", "iam-file", "file");

    private record Window(long start, long end) {
    }

    private static final class Count {
        long executions;
        long allocations;
        long bytes;
    }

    private static String category(RecordedEvent event) {
        var stack = event.getStackTrace();
        if (stack == null) {
            return "unknown";
        }
        for (var frame : stack.getFrames()) {
            if (!frame.isJavaFrame()) {
                continue;
            }
            String name = frame.getMethod().getType().getName();
            if (name.startsWith("com.mysql.")) return "mysql";
            if (name.startsWith("com.alibaba.druid.")) return "druid";
            if (name.startsWith("org.apache.ibatis.") || name.startsWith("com.baomidou.")) return "mybatis";
            if (name.startsWith("com.fasterxml.jackson.") || name.startsWith("com.alibaba.fastjson")) return "json";
            if (name.startsWith("org.springframework.security.") || name.startsWith("com.nimbusds.")) return "security";
            if (name.startsWith("org.springframework.data.redis.") || name.startsWith("io.lettuce.")) return "redis";
            if (name.startsWith("org.springframework.")) return "spring";
            if (name.startsWith("io.netty.")) return "netty";
            if (name.startsWith("reactor.")) return "reactor";
            if (name.startsWith("sun.security.ssl.") || name.startsWith("javax.net.ssl.")) return "tls";
            if (name.startsWith("sun.security.") || name.startsWith("java.security.") ||
                    name.startsWith("javax.crypto.") || name.startsWith("com.sun.crypto.")) return "crypto";
            if (name.startsWith("org.apache.tomcat.") || name.startsWith("org.apache.catalina.") ||
                    name.startsWith("org.apache.coyote.")) return "tomcat";
            if (name.startsWith("com.ingot.")) return "ingot";
            if (name.startsWith("ch.qos.logback.") || name.startsWith("org.slf4j.")) return "logging";
            if (name.startsWith("io.micrometer.")) return "metrics";
        }
        return "other";
    }

    private static void summarize(String role, Path directory, List<Window> windows, StringBuilder lines)
            throws IOException {
        List<Map<String, Count>> counters = new ArrayList<>();
        windows.forEach(window -> counters.add(new TreeMap<>()));
        long first = Long.MAX_VALUE;
        long last = Long.MIN_VALUE;
        try (var recording = new RecordingFile(directory.resolve(role + ".jfr"))) {
            while (recording.hasMoreEvents()) {
                RecordedEvent event = recording.readEvent();
                long time = event.getStartTime().toEpochMilli();
                String type = event.getEventType().getName();
                if ("jdk.DataLoss".equals(type)) {
                    throw new IllegalStateException(role + " JFR 发生数据丢失");
                }
                if ("jdk.CPULoad".equals(type)) {
                    first = Math.min(first, time);
                    last = Math.max(last, time);
                    continue;
                }
                boolean execution = "jdk.ExecutionSample".equals(type);
                if (!execution && !"jdk.ObjectAllocationSample".equals(type)) {
                    continue;
                }
                for (int i = 0; i < windows.size(); i++) {
                    var window = windows.get(i);
                    if (time >= window.start() && time < window.end()) {
                        Count count = counters.get(i).computeIfAbsent(category(event), unused -> new Count());
                        if (execution) {
                            count.executions++;
                        } else {
                            count.allocations++;
                            count.bytes = Math.addExact(count.bytes, event.getLong("weight"));
                        }
                        break;
                    }
                }
            }
        }
        if (first > windows.getFirst().start() || last < windows.getLast().end()) {
            throw new IllegalStateException(role + " 采样未覆盖全部窗口");
        }
        for (int i = 0; i < windows.size(); i++) {
            var groups = counters.get(i);
            if (groups.isEmpty()) {
                throw new IllegalStateException(role + " 空采样窗口 " + i);
            }
            for (var item : groups.entrySet()) {
                Count count = item.getValue();
                lines.append(i).append('\t').append(role).append('\t').append(item.getKey()).append('\t')
                        .append(count.executions).append('\t').append(count.allocations).append('\t')
                        .append(count.bytes).append('\n');
            }
        }
    }

    /** 接受毫秒起止时间表及六个服务的隔离录制目录，校验全部成功后一次性输出。 */
    public static void main(String[] args) throws IOException {
        List<Window> windows = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of(args[0]))) {
            String[] pair = line.split("\\s+");
            if (pair.length != 2) {
                throw new IllegalArgumentException("窗口字段不完整");
            }
            var window = new Window(Long.parseLong(pair[0]), Long.parseLong(pair[1]));
            if (window.start() <= 0 || window.end() <= window.start() ||
                    (!windows.isEmpty() && windows.getLast().end() > window.start())) {
                throw new IllegalArgumentException("窗口无效或重叠");
            }
            windows.add(window);
        }
        if (windows.isEmpty()) {
            throw new IllegalArgumentException("缺少时间窗");
        }
        var lines = new StringBuilder("seq\trole\tcomponent\texecutions\tallocations\tweightBytes\n");
        for (String role : ROLES) {
            summarize(role, Path.of(args[1]), windows, lines);
        }
        System.out.print(lines);
    }
}
