package com.ingot.env;

import java.io.*;
import java.nio.file.*;
import java.util.*;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Environment.*;
import static com.ingot.env.Formats.*;
import static com.ingot.env.Store.*;

/**
 * <p>命令行和 Gradle 共用的环境准备入口，环境目录按项目根解析。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class Main {
    static final String CHECK = "check", SETUP = "setup", INIT = "init", INVENTORY = "inventory";
    private static final String SECRETS = "secrets", REPORT = "--report", INTERACTIVE = "--interactive";
    static final String CONFIG = "--config-dir", COMPOSE = "--compose-env";
    private static final String ROOT = "--root", ENV = "--env", SERVICE = "--service", PROCESS = "--process-env";
    private static final Set<String> SWITCHES = Set.of(PROCESS, REPORT, INTERACTIVE);
    static final String STATUS = "远端 Nacos 发布、账本就绪、真实服务启动均未验证。";
    private static final Set<String> LIFECYCLE = Set.of("plan", "rotate", "revoke", "status", "resume",
            "retire", "restore", "publish", "bootstrap");
    private final Path root;

    Main(Path root) {
        this.root = root;
    }

    /**
     * 首个参数由脚本或插件提供仓库根目录。错误仅输出安全提示。
     */
    public static void main(String[] args) {
        try {
            var app = new Main(Path.of(args[0]).toRealPath());
            app.run(args.length == 1 ? new String[]{SETUP, ENV, DEV} : Arrays.copyOfRange(args, 1, args.length));
        } catch (Problem e) {
            System.err.println("[未完成] " + e.getMessage());
            System.exit(1);
        } catch (Exception | LinkageError e) {
            String path = e instanceof FileSystemException f ? " " + f.getFile() : "";
            System.err.println("请核对路径、权限、JDK 和输入格式" + path + " (" + e.getClass().getSimpleName() + ")");
            System.exit(1);
        }
    }

    private static Map<String, String> options(String action, String[] args) {
        var old = Arrays.asList(args);
        if (old.contains(ROOT)) {
            int index = old.indexOf(ROOT), envIndex = old.indexOf(ENV);
            String env = envIndex >= 0 && envIndex + 1 < args.length ? args[envIndex + 1] : "<环境>";
            if (DEV.equals(env)) throw new Problem("--root 已移除，DEV 请使用固定的 services-env/env.gradle");
            String directory = index + 1 < args.length ? args[index + 1] : "<旧父目录>";
            throw new Problem("--root 已移除，请改用 --env-root \"" + directory + "\"，其下固定 test、prod 子目录");
        }
        require(!old.contains(EnvironmentDirectories.LEGACY_OPTION),
                "--env-dir 已停用。请改用 --env-root <环境根目录>，其下固定 test、prod 子目录；缺省为仓库同级的 ingot-env");
        require(SETUP.equals(action) || CHECK.equals(action) || INIT.equals(action) || INVENTORY.equals(action) || LIFECYCLE.contains(action) || SECRETS.equals(action),
                "请通过 --help 查看环境与密钥操作。新建和导入请配置 env.gradle 后运行 setup。");
        var allowed = new HashSet<>(Set.of(ENV, EnvironmentDirectories.OPTION));
        if (SECRETS.equals(action)) allowed.addAll(List.of(REPORT, INTERACTIVE));
        if (CHECK.equals(action)) allowed.addAll(List.of(CONFIG, COMPOSE, SERVICE, PROCESS));
        var values = new HashMap<String, String>();
        for (int i = 1; i < args.length; i++) {
            String name = args[i];
            require(allowed.contains(name) && !values.containsKey(name), "参数无效或重复，请查看 --help");
            if (!SWITCHES.contains(name))
                require(++i < args.length && !args[i].isBlank() && !args[i].startsWith("--"), name + " 缺少值");
            values.put(name, SWITCHES.contains(name) ? "" : args[i]);
        }
        require(ENVS.contains(values.getOrDefault(ENV, "")), "请指定 --env dev|test|prod");
        require(!values.containsKey(SERVICE) || values.containsKey(PROCESS), "--service 仅用于 --process-env");
        return values;
    }

    static Path absolute(String value) {
        return Path.of(value).toAbsolutePath().normalize();
    }

    private Path config(Store store) {
        return (store.dev ? root.resolve("services-env") : store.base).resolve(DevSettings.FILE);
    }

    private void run(String[] args) throws Exception {
        String action = args[0];
        Map<String, String> options;
        try {
            options = options(action, args);
        } catch (Problem usage) {
            System.err.println(usage.getMessage());
            System.exit(2);
            return;
        }
        String env = options.get(ENV);
        if (SECRETS.equals(action)) {
            require(!options.containsKey(REPORT) || !options.containsKey(INTERACTIVE), "报告与交互模式不可同时指定");
            Path base = EnvironmentDirectories.resolve(root, env, options.get(EnvironmentDirectories.OPTION), System.getenv(), true);
            var store = new Store(root, base, env);
            boolean menu = !options.containsKey(REPORT) && (System.console() != null || options.containsKey(INTERACTIVE));
            new SecretsConsole(store, env, config(store)).run(menu);
            return;
        }
        if (LIFECYCLE.contains(action)) {
            require(options.size() == 1, "密钥操作仅接受 --env，使用受控签发目录");
            String python = File.separatorChar == '/' ? "python3" : "python";
            int result = new ProcessBuilder(python, "-B", root.resolve("services-env/lifecycle.py").toString(),
                    action, env).inheritIO().start().waitFor();
            require(result == 0, "请检查 Python、cryptography、签发目录与授权");
            return;
        }
        if (options.containsKey(PROCESS)) {
            require(options.keySet().equals(Set.of(ENV, PROCESS, SERVICE, CONFIG)) && ALL_SERVICES.contains(options.get(SERVICE)),
                    "直注需要 --env、--service、--config-dir");
            var contract = new Contract(root, env, absolute(options.get(CONFIG)).toRealPath(), System.getenv());
            new Environment(contract).process(options.get(SERVICE), System.getenv());
            System.out.println("单进程检查通过。跨服务配对仍需核对。" + STATUS);
            return;
        }
        if (INVENTORY.equals(action)) {
            String report;
            try {
                Path base = EnvironmentDirectories.resolve(root, env, options.get(EnvironmentDirectories.OPTION), System.getenv(), true);
                var store = new Store(root, base, env);
                try (var ignored = store.session(true)) {
                    report = new Preparation(store, env).inventory(config(store));
                }
            } catch (Exception failure) {
                // Check 的提示可能包含私有路径、来源摘要或输入字段，不转发到可归档的清单。
                throw new Problem("盘点未通过。请在受控准备机运行 check 并核对签发根及备份，未生成清单。");
            }
            System.out.print(report);
            return;
        }
        Path base = EnvironmentDirectories.resolve(root, env, options.get(EnvironmentDirectories.OPTION), System.getenv());
        var store = new Store(root, base, env);
        if (INIT.equals(action)) {
            TargetInit.LedgerJob ledger;
            try (var ignored = store.session(true)) {
                DevSettings settings = new Preparation(store, env).configured(config(store), true, Map.of());
                ledger = new TargetInit(root, base, env).run(settings.initialize());
            }
            if (ledger != null) ledger.finish(root);
            System.out.println("[已完成] " + env + " 初始化已处理所选目标");
            return;
        }
        String suffix = env.substring(0, 1).toUpperCase(Locale.ROOT) + env.substring(1);
        boolean checking = CHECK.equals(action);
        if (checking && Files.notExists(base))
            throw new Problem("尚未准备环境。请先运行 ingotSetup" + suffix + " 或 setup.sh setup --env " + env);
        TargetInit.LedgerJob job = null;
        DevSettings prepared;
        try (var ignored = store.session(checking)) {
            var preparation = new Preparation(store, env);
            prepared = preparation.configured(config(store), checking, options);
            if (checking) return;
            new SecretsConsole(store, env, config(store)).afterSetup(preparation);
            if (prepared.initialize().apply() && prepared.mode() == DevSettings.Mode.NEW)
                job = new TargetInit(root, base, env).run(prepared.initialize());
        }
        if (prepared.initialize().apply()) {
            if (prepared.mode() == DevSettings.Mode.NEW) {
                if (job != null) job.finish(root);
                System.out.println("[已完成] " + env + " 初始化已处理所选目标");
            } else System.out.println("只有 NEW 会在 Setup 后自动初始化。需要时运行 init --env " + env);
        } else if (prepared.initialize().selected()) {
            System.out.println("初始化已配置但未开启 apply。执行请运行 init --env " + env);
        }
    }
}
