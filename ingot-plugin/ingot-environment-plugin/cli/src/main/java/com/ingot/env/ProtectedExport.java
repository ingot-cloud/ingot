package com.ingot.env;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import static com.ingot.env.Formats.*;
import static com.ingot.env.PrivateFiles.OS;

/**
 * 在只读环境锁内把已核验材料送入 age，最后用同一密文绑定已公布的标准包摘要。
 * @author jy
 * @since 1.0.0
 */
public final class ProtectedExport {
    private ProtectedExport() {}

    private static void entry(TarArchiveOutputStream tar, String name, byte[] data) throws IOException {
        var member = new TarArchiveEntry(name);
        member.setSize(data.length);
        member.setMode(0600);
        member.setModTime(0);
        tar.putArchiveEntry(member);
        tar.write(data);
        tar.closeArchiveEntry();
    }

    private static void verifyFrontend(Contract contract, long minimum, String expected) throws Exception {
        var manifest = TransportManifest.verify(contract, contract.hybrid);
        var actual = new TreeSet<String>();
        var sha = MessageDigest.getInstance("SHA-256");
        for (var root : (List<?>) contract.hybrid.get(Contract.TRUSTED_ROOTS)) {
            var der = Base64.getDecoder().decode((String) root);
            actual.add(HexFormat.of().formatHex(sha.digest(der)));
        }
        require(String.join(",", actual).equals(expected) && ((Number) manifest.get("generation")).longValue() >= minimum,
                "前端根或最低世代与本次加密快照不一致");
    }

    /** 由发布插件以独立进程启动。控制管道仅传输非敏感标识。 */
    public static void main(String[] args) {
        PrintStream control = System.out;
        System.setOut(System.err);
        Process crypto = null;
        try {
            Path root = Path.of(args[0]).toRealPath();
            String env = args[1];
            var services = new TreeSet<>(List.of(args[3].split(",")));
            require(Set.of("test", "prod").contains(env) && !services.isEmpty() && Contract.ALL_SERVICES.containsAll(services), "交付范围错误");
            Path base = EnvironmentDirectories.resolve(root, env, args[2].isEmpty() ? null : args[2], System.getenv());
            Path output = Path.of(args[11]).toFile().getCanonicalFile().toPath();
            require(!output.startsWith(base) && !base.startsWith(output), "发布输出与环境目录重叠");
            var requirements = json(Files.readString(Path.of(args[10])));
            var imports = map(requirements.get("imports"));
            var store = new Store(root, base, env);
            Path credential = Path.of(args[6]);
            OS.safe(credential);
            if ("PASSPHRASE".equals(args[5])) OS.verify(credential);
            var sums = new TreeMap<String,String>();
            crypto = new ProcessBuilder(args[4], "encrypt", args[5], credential.toString())
                    .redirectOutput(Path.of(args[7]).toFile()).start();
            var ready = crypto.errorReader().readLine();
            require(ready != null && ready.matches("READY(?: [0-9a-f]{64})?"), "age 初始化失败");
            try (var tar = new TarArchiveOutputStream(crypto.getOutputStream())) {
                String instance;
                boolean managedAuditUser;
                try (var lock = store.session(true)) {
                    new Preparation(store, env).configured(base.resolve(DevSettings.FILE), true, Map.of("--env", env));
                    var tracked = strings(store.inspect().get("files"));
                    String prefix = "nacos/" + Contract.group(env) + "/";
                    var contract = new Contract(root, env, base.resolve(prefix),
                            Formats.parse(OS.read(store.path(Outputs.runtimePath(Environment.COMMON))), Environment.COMMON));
                    require(contract.auditMode.equals(requirements.getOrDefault("auditMode", "LOCAL")),
                            "交付包与受控环境的审计模式不一致");
                    managedAuditUser = services.contains(Contract.AUDIT)
                            && Boolean.TRUE.equals(json(OS.read(base.resolve(Store.MATERIAL))).get("managedAuditUser"));
                    require(contract.services.containsAll(services), "交付范围含未启用的服务");
                    if (args.length > 14) {
                        require(args.length == 16, "前端核验参数不完整");
                        verifyFrontend(contract, Long.parseLong(args[14]), args[15]);
                    }
                    instance = (String) contract.ledger.get(Contract.INCARNATION);
                    var names = new TreeSet<>(List.of(ComposeInput.FILE, Outputs.runtimePath(Environment.COMMON)));
                    for (String service : services) {
                        names.add(Outputs.runtimePath(service));
                        if (FieldKeyRings.DOMAINS.contains(service)) names.add(FieldKeyRings.fileName(service));
                        require(contract.imports.get(service).equals(imports.get(service)), "已有包与准备机的配置范围不符");
                        contract.imports.get(service).forEach(n -> names.add(prefix + n));
                    }
                    for (String name : names) {
                        String value = OS.read(store.path(name));
                        require(value != null && hash(value).equals(tracked.get(name)), "受控材料已变化");
                        sums.put(name, hash(value));
                        entry(tar, name, value.getBytes(StandardCharsets.UTF_8));
                    }
                }
                String version = hash(dump(sums));
                control.println(ready + " " + version);
                control.flush();
                String digest = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII)).readLine();
                require(digest != null && digest.matches("[0-9a-f]{64}"), "缺少原应用包摘要");
                entry(tar, "manifest.json", dump(Map.ofEntries(
                        Map.entry("environment", env), Map.entry("services", services), Map.entry("files", sums),
                        Map.entry("managedAuditUser", managedAuditUser),
                        Map.entry("applicationSha256", digest), Map.entry("customer", args[8]), Map.entry("batch", args[9]),
                        Map.entry("configVersion", version), Map.entry("instance", instance),
                        Map.entry("applicationVersion", args[12]), Map.entry("buildId", args[13]))).getBytes(StandardCharsets.UTF_8));
            }
            require(crypto.waitFor() == 0, "age 加密未完成");
        } catch (Exception e) {
            if (crypto != null) crypto.destroyForcibly();
            System.err.println("受保护交付失败，请核对 Check、凭据权限及 age 工具");
            System.exit(1);
        }
    }
}
