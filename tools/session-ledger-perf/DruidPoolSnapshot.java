import com.sun.management.OperatingSystemMXBean;
import com.sun.tools.attach.VirtualMachine;
import javax.management.Attribute;
import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.HashMap;

/** Emits numeric Druid and JVM counters using a local connection to the target process. */
public class DruidPoolSnapshot {
    private static final String[] ATTRIBUTES = {
            "ActiveCount", "MaxActive", "PoolingCount", "WaitThreadCount", "NotEmptyWaitCount", "NotEmptyWaitNanos"
    };

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args.length > 2 || !args[0].matches("[1-9][0-9]*")
                || (args.length == 2 && !args[1].equals("runtime") && !args[1].equals("pool-runtime"))) {
            throw new IllegalArgumentException("Usage: java DruidPoolSnapshot.java PID [runtime|pool-runtime]");
        }
        boolean readPool = args.length == 1 || args[1].equals("pool-runtime");
        boolean readRuntime = args.length == 2;
        var vm = VirtualMachine.attach(args[0]);
        String address;
        try {
            address = vm.startLocalManagementAgent();
        } finally {
            vm.detach();
        }
        try (var connector = JMXConnectorFactory.connect(new JMXServiceURL(address));
             var input = new BufferedReader(new InputStreamReader(System.in))) {
            var beans = connector.getMBeanServerConnection();
            var pattern = new ObjectName("com.alibaba.druid:type=DruidDataSource,id=*");
            var names = readPool ? beans.queryNames(pattern, null) : null;
            if (readPool && names.size() != 1) {
                throw new IllegalStateException("Expected exactly one Druid pool, found " + names.size());
            }
            var os = readRuntime ? ManagementFactory.getPlatformMXBean(beans, OperatingSystemMXBean.class) : null;
            var collectors = readRuntime ? ManagementFactory.getPlatformMXBeans(beans, GarbageCollectorMXBean.class) : null;
            if (readRuntime && (os == null || collectors.isEmpty())) {
                throw new IllegalStateException("JVM CPU or GC counters are unavailable");
            }
            for (String line; (line = input.readLine()) != null;) {
                if (!line.equals("sample") || (readPool && !names.equals(beans.queryNames(pattern, null)))) {
                    throw new IllegalStateException("Invalid sample request or Druid pool changed");
                }
                var sample = new StringBuilder("{\"sampledAtMs\":").append(System.currentTimeMillis());
                if (readPool) sample.append(poolSnapshot(beans, names.iterator().next()));
                if (readRuntime) {
                    long cpuNanos = os.getProcessCpuTime();
                    long collections = 0;
                    long gcMillis = 0;
                    for (var collector : collectors) {
                        long count = collector.getCollectionCount();
                        long elapsed = collector.getCollectionTime();
                        if (count < 0 || elapsed < 0) throw new IllegalStateException("GC counters are unavailable");
                        collections += count;
                        gcMillis += elapsed;
                    }
                    if (cpuNanos < 0) throw new IllegalStateException("JVM CPU counter is unavailable");
                    sample.append(",\"cpuNanos\":").append(cpuNanos)
                            .append(",\"gcCount\":").append(collections).append(",\"gcMillis\":").append(gcMillis);
                }
                System.out.println(sample.append('}'));
            }
        }
    }

    private static String poolSnapshot(MBeanServerConnection beans, ObjectName name) throws Exception {
        var counts = new HashMap<String, Long>();
        for (Attribute attribute : beans.getAttributes(name, ATTRIBUTES).asList()) {
            if (!(attribute.getValue() instanceof Number counter) || counter.longValue() < 0) {
                throw new IllegalStateException("Invalid Druid numeric attribute");
            }
            counts.put(attribute.getName(), counter.longValue());
        }
        if (counts.size() != ATTRIBUTES.length || counts.get("MaxActive") == 0) {
            throw new IllegalStateException("Druid attributes are incomplete");
        }
        return """
                ,"active":%d,"maximum":%d,"idle":%d,"waiting":%d,"waitCount":%d,"waitNanos":%d\
                """.formatted(counts.get("ActiveCount"), counts.get("MaxActive"), counts.get("PoolingCount"),
                counts.get("WaitThreadCount"), counts.get("NotEmptyWaitCount"), counts.get("NotEmptyWaitNanos"));
    }
}
