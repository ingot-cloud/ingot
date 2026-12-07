package com.ingot.env;

import java.io.*;
import java.nio.file.*;
import java.util.*;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Environment.*;
import static com.ingot.env.Formats.*;
import static com.ingot.env.PrivateFiles.OS;
import static com.ingot.env.Store.*;

/**
 * <p>命令行和 Gradle 共用的环境准备入口，环境目录按项目根解析。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class Main {
    static final String INIT = "init", IMPORT = "import", PREPARE = "prepare", CHECK = "check", SETUP = "setup";
    static final String CONFIG = "--config-dir", FROM = "--from-dir", COMPOSE = "--compose-env";
    static final String PREVIEW = "--dry-run";
    private static final String ROOT = "--root", ENV = "--env", SERVICE = "--service", PROCESS = "--process-env";
    static final String STATUS = "远端 Nacos 发布、账本就绪、真实服务启动均未验证。";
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
            throw new Problem("--root 已移除，请改用 --env-dir \"" + Path.of(directory).resolve(env) + "\"");
        }
        require(!old.contains("--new-dev") && !old.contains("--separate-from-legacy"),
                "首次新建请在 env.gradle 确认 mode = 'NEW' 后运行 Setup");
        var flags = Set.of(PREVIEW, PROCESS);
        var allowed = new HashSet<>(Set.of(ENV, EnvironmentDirectories.OPTION));
        switch (action) {
            case SETUP, INIT -> {
            }
            case IMPORT -> allowed.addAll(List.of(FROM, CONFIG, PREVIEW));
            case PREPARE -> allowed.add(CONFIG);
            case CHECK -> allowed.addAll(List.of(CONFIG, COMPOSE, SERVICE, PROCESS));
            default -> throw new Problem("未知命令，请查看 --help");
        }
        var values = new HashMap<String, String>();
        for (int i = 1; i < args.length; i++) {
            String name = args[i];
            require(allowed.contains(name) && !values.containsKey(name), "参数无效或重复，请查看 --help");
            if (!flags.contains(name))
                require(++i < args.length && !args[i].isBlank() && !args[i].startsWith("--"), name + " 缺少值");
            values.put(name, flags.contains(name) ? "" : args[i]);
        }
        require(ENVS.contains(values.getOrDefault(ENV, "")), "请指定 --env dev|test|prod");
        require(!IMPORT.equals(action) || values.keySet().containsAll(List.of(FROM, CONFIG)), "导入需要 --from-dir 和 --config-dir");
        require(!values.containsKey(SERVICE) || values.containsKey(PROCESS), "--service 仅用于 --process-env");
        return values;
    }

    static Path absolute(String value) {
        return Path.of(value).toAbsolutePath().normalize();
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
        if (options.containsKey(PROCESS)) {
            require(options.keySet().equals(Set.of(ENV, PROCESS, SERVICE, CONFIG)) && SERVICES.contains(options.get(SERVICE)),
                    "直注需要 --env、--service、--config-dir");
            var contract = new Contract(root, env, absolute(options.get(CONFIG)).toRealPath());
            new Environment(contract).process(options.get(SERVICE), System.getenv());
            System.out.println("单进程检查通过。跨服务配对仍需核对。" + STATUS);
            return;
        }
        Path base = EnvironmentDirectories.resolve(root, env, options.get(EnvironmentDirectories.OPTION), System.getenv());
        var store = new Store(root, base, env);
        String suffix = env.substring(0, 1).toUpperCase(Locale.ROOT) + env.substring(1);
        if (CHECK.equals(action) && Files.notExists(base))
            throw new Problem("尚未准备环境。请先运行 ingotSetup" + suffix + " 或 setup.sh setup --env " + env);
        try (var ignored = store.session(CHECK.equals(action) || options.containsKey(PREVIEW))) {
            Path config = (store.dev ? root.resolve("services-env") : base).resolve(DevSettings.FILE);
            var preparation = new Preparation(store, env);
            if (SETUP.equals(action) || Files.exists(config, LinkOption.NOFOLLOW_LINKS)) {
                require(SETUP.equals(action) || CHECK.equals(action) || PREPARE.equals(action) && options.keySet().stream().allMatch(Set.of(ENV, EnvironmentDirectories.OPTION)::contains),
                        "本环境由 env.gradle 管理，请编辑后重新运行 Setup");
                preparation.configured(config, CHECK.equals(action), options);
                return;
            }
            if (CHECK.equals(action) && !store.dev && !options.containsKey(COMPOSE))
                throw new Problem("请先运行 ingotSetup" + suffix + " 接管 " + base + " 并生成 compose.env");
            if (INIT.equals(action)) {
                require(!store.inspect().containsKey(DevSettings.STATE), "已托管环境缺少 env.gradle，请恢复成套备份");
                Path path = store.path(INPUT);
                boolean create = OS.read(path) == null;
                if (create) {
                    String template = file(root.resolve("services-env/inputs.env.example"));
                    if (!store.dev)
                        template = template.replace("# NACOS_SERVER_ADDR=localhost:8848", "NACOS_SERVER_ADDR=");
                    OS.atomic(path, template, false);
                }
                System.out.println("请在 " + path + " 核对接入值和 IAM_DATABASE。已有内容保留。");
                return;
            }
            preparation.execute(action, options, null);
        }
    }
}
