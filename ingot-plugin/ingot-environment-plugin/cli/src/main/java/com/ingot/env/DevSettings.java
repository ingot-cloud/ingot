package com.ingot.env;

import com.ingot.declarations.LiteralDeclarations;
import com.ingot.declarations.Workspace;

import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Environment.scopedInput;
import static com.ingot.env.Formats.*;

/**
 * <p>插件和脚本共用的声明式环境配置。只读取 Groovy 语法树中的分组和字面量，
 * 不执行脚本，也不向 Gradle 守护进程传递本机配置。</p>
 *
 * @author jy
 * @since 1.0.0
 */
record DevSettings(Mode mode, Path runtime, Path config, Idea idea, String confirmSource, Map<String, String> inputs,
                   Map<String, String> compose, Initialize initialize, FieldKeys fieldCrypto) {
    static final String FILE = "env.gradle", TEMPLATE = FILE + ".example", STATE = "devSettings";
    private static final String ROOT = "ingotEnvironment", EXTRA = "overrides";
    private static final Map<String, Map<String, String>> FIELDS = Map.of(
            "nacos", Map.of("serverAddr", Contract.ADDRESS, "namespace", Contract.NAMESPACE,
                    "username", "NACOS_USERNAME", "password", "NACOS_PASSWORD"),
            "mysql", Map.of("host", "MYSQL_HOST", "port", "MYSQL_PORT", "username", "MYSQL_USERNAME",
                    "password", "MYSQL_PASSWORD", "iamDatabase", DATABASE, "auditDatabase", AuditEnvironment.DATABASE,
                    "authDatabase", scopedInput(AUTH, MYSQL_DATABASE),
                    "memberDatabase", scopedInput(MEMBER, MYSQL_DATABASE),
                    "fileDatabase", scopedInput("file", MYSQL_DATABASE),
                    "securityDatabase", scopedInput(SECURITY_SERVICE, MYSQL_DATABASE)),
            "redis", Map.of("host", "REDIS_HOST", "port", "REDIS_PORT", "password", "REDIS_PASSWORD"),
            "minio", Map.of("endpoint", "MINIO_URL", "accessKey", "MINIO_ACCESS_KEY", "secretKey", "MINIO_SECRET_KEY"));

    /**
     * <p>实例密钥的来源。NEW 首次生成，IMPORT 取自外部成套材料。已托管环境始终复用已保存的材料。</p>
     * @author jy
     * @since 1.0.0
     */
    enum Mode { NEW, IMPORT }

    /**
     * <p>本机运行项类型。关闭时只移除此前托管且未手改的运行项。</p>
     * @author jy
     * @since 1.0.0
     */
    enum Idea { SPRING_BOOT, APPLICATION, DISABLED }

    /**
     * <p>显式初始化选择。缺省分组不连接数据库或 Nacos。</p>
     *
     * @param databases 要处理的业务库和可选的 audit 库
     * @param present 配置文件里是否写了 initialize 分组的字段
     * @author jy
     * @since 1.0.0
     */
    record Initialize(List<String> databases, boolean nacos, boolean ledger, boolean apply, boolean overwrite,
                      String adminUsername, String adminPassword, String platformPassword, boolean present) {
        static final Initialize NONE = new Initialize(List.of(), false, false, false, false, "", "", "", false);

        boolean selected() {
            return !databases.isEmpty() || nacos || ledger;
        }
    }

    /**
     * <p>只有算法、作用域、来源路径和版本选择。禁止在声明文件中填写密钥。</p>
     * @author jy
     * @since 1.0.0
     */
    record FieldKeys(String suite, String scope, Path source, String stage, String active) {}

    static DevSettings parse(Path path, String text, String environment) {
        var values = new TreeMap<String, String>();
        Map<String, Object> declarations;
        try {
            declarations = LiteralDeclarations.read(FILE, text, LiteralDeclarations.environmentGroups());
            // release 分组只供镜像和交付任务使用。这里只校验写法，不进入运行文件和一致性判断。
            Workspace.release(environment, declarations);
        } catch (IllegalArgumentException e) {
            throw new Problem(e.getMessage());
        }
        declarations.forEach((key, value) -> {
            if (key.startsWith(ROOT + ".release.")) return;
            if ((ROOT + ".initialize.databases").equals(key) && value instanceof List<?> list) {
                values.put("initialize.databases", list.stream().map(String::valueOf).collect(Collectors.joining(",")));
                return;
            }
            require(!(value instanceof List<?>), FILE + " 字段需要单个值");
            values.put(key.substring(ROOT.length() + 1), value.toString());
        });
        Initialize initialize = initialize(values);
        Mode mode;
        try {
            mode = Mode.valueOf(Objects.toString(values.remove("mode"), ""));
        } catch (IllegalArgumentException e) {
            throw new Problem("请在 env.gradle 中填写 mode。全新环境选 NEW，接入已在使用的环境选 IMPORT。");
        }
        String enabled = values.getOrDefault("idea.enabled", "true");
        String type = values.getOrDefault("idea.configurationType", Idea.SPRING_BOOT.name());
        values.remove("idea.enabled");
        values.remove("idea.configurationType");
        require(Set.of("true", "false").contains(enabled), "idea.enabled 须为 true 或 false");
        require(Set.of(Idea.SPRING_BOOT.name(), Idea.APPLICATION.name()).contains(type),
                "idea.configurationType 须为 SPRING_BOOT 或 APPLICATION");
        Idea idea = Boolean.parseBoolean(enabled) ? Idea.valueOf(type) : Idea.DISABLED;
        if (!Contract.DEV.equals(environment)) idea = Idea.DISABLED;
        Path team = directory(path, values.remove("importDir"));
        Path runtime = directory(path, values.remove("runtimeDir"));
        Path config = directory(path, values.remove("configDir"));
        if (team != null) {
            require(runtime == null && config == null, "importDir 和分开的来源目录只能选一种");
            runtime = team.resolve(Environment.RUNTIME);
            config = team.resolve("nacos").resolve(Contract.group(environment));
        }
        require(mode == Mode.IMPORT ? runtime != null && config != null : runtime == null,
                "IMPORT 需要配套运行文件和快照。只有 NEW 预制材料可单独指定 configDir");
        var fieldCrypto = new FieldKeys(values.remove("fieldCrypto.suite"), values.remove("fieldCrypto.scope"),
                directory(path, values.remove("fieldCrypto.sourceDir")), values.remove("fieldCrypto.stageVersion"),
                values.remove("fieldCrypto.activeVersion"));
        require(mode == Mode.NEW && fieldCrypto.source() == null
                        || fieldCrypto.stage() == null && fieldCrypto.active() == null,
                "IMPORT 和接管原材料时不能本地轮换字段密钥");
        String confirm = values.remove("confirmSource");
        var inputs = new TreeMap<String, String>();
        FIELDS.forEach((group, fields) -> fields.forEach((name, key) -> {
            String value = values.remove(group + "." + name);
            if (value != null && !value.isEmpty()) inputs.put(key, value);
        }));
        var compose = new TreeMap<String, String>();
        values.forEach((name, value) -> {
            if (name.startsWith("compose.")) {
                require(!Contract.DEV.equals(environment), "compose 分组用于 TEST 和 PROD");
                compose.put(name.substring("compose.".length()), value);
                return;
            }
            require(name.matches("overrides\\.[A-Z][A-Z0-9_]*"), "env.gradle 中有未定义字段，请对照模板检查");
            String key = name.substring(EXTRA.length() + 1);
            require(!key.startsWith("SETUP_") && inputs.putIfAbsent(key, value) == null, "重复或无效的覆盖项 " + key);
        });
        env(inputs);
        return new DevSettings(mode, runtime, config, idea, confirm, inputs, compose, initialize, fieldCrypto);
    }

    private static Initialize initialize(Map<String, String> values) {
        var keys = values.keySet().stream().filter(key -> key.startsWith("initialize.")).sorted().toList();
        if (keys.isEmpty()) return Initialize.NONE;
        var picked = new LinkedHashMap<String, String>();
        for (String key : keys) {
            String name = key.substring("initialize.".length());
            require(Set.of("databases", "nacos", "ledger", "apply", "overwrite", "adminUsername", "adminPassword",
                    "platformPassword").contains(name), "initialize 中有未定义字段，请对照模板检查");
            picked.put(name, values.remove(key));
        }
        var seen = new LinkedHashSet<String>();
        var databases = new ArrayList<String>();
        for (String name : picked.getOrDefault("databases", "").split(",")) {
            String database = name.trim();
            if (database.isEmpty()) continue;
            require(com.ingot.bootstrap.InstallScripts.DATABASES.contains(database) && seen.add(database),
                    "initialize.databases 只能填写 iam、auth、member、security、file、audit，且不能重复");
            databases.add(database);
        }
        String password = picked.getOrDefault("platformPassword", "");
        require(!password.contains("\n") && !password.contains("\r") && password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 72,
                "initialize.platformPassword 需要单行，且不超过 72 字节");
        return new Initialize(List.copyOf(databases), flag(picked, "nacos"), flag(picked, "ledger"), flag(picked, "apply"),
                flag(picked, "overwrite"), picked.getOrDefault("adminUsername", ""), picked.getOrDefault("adminPassword", ""),
                password, true);
    }

    private static boolean flag(Map<String, String> picked, String name) {
        String value = picked.get(name);
        if (value == null) return false;
        require(Set.of("true", "false").contains(value), "initialize." + name + " 须为 true 或 false");
        return Boolean.parseBoolean(value);
    }

    private static Path directory(Path path, String value) {
        return value == null || value.isBlank() ? null : path.getParent().resolve(value).normalize();
    }
}
