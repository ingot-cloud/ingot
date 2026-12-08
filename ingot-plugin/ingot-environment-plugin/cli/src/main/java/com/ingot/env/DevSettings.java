package com.ingot.env;

import com.ingot.declarations.LiteralDeclarations;

import java.nio.file.Path;
import java.util.*;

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
                   Map<String, String> compose) {
    static final String FILE = "env.gradle", TEMPLATE = FILE + ".example", STATE = "devSettings";
    private static final String ROOT = "ingotEnvironment", EXTRA = "overrides";
    private static final Map<String, Map<String, String>> FIELDS = Map.of(
            "nacos", Map.of("serverAddr", Contract.ADDRESS, "namespace", Contract.NAMESPACE,
                    "username", "NACOS_USERNAME", "password", "NACOS_PASSWORD"),
            "mysql", Map.of("host", "MYSQL_HOST", "port", "MYSQL_PORT", "username", "MYSQL_USERNAME",
                    "password", "MYSQL_PASSWORD", "iamDatabase", DATABASE,
                    "authDatabase", scopedInput(AUTH, MYSQL_DATABASE),
                    "memberDatabase", scopedInput(MEMBER, MYSQL_DATABASE),
                    "securityDatabase", scopedInput(SECURITY_SERVICE, MYSQL_DATABASE)),
            "redis", Map.of("host", "REDIS_HOST", "port", "REDIS_PORT", "password", "REDIS_PASSWORD"),
            "minio", Map.of("endpoint", "MINIO_URL", "accessKey", "MINIO_ACCESS_KEY", "secretKey", "MINIO_SECRET_KEY"));

    /**
     * <p>首次来源。已托管环境始终复用原材料。</p>
     * @author jy
     * @since 1.0.0
     */
    enum Mode { NEW, IMPORT, EXISTING }

    /**
     * <p>本机运行项类型。关闭时只移除此前托管且未手改的运行项。</p>
     * @author jy
     * @since 1.0.0
     */
    enum Idea { SPRING_BOOT, APPLICATION, DISABLED }

    static DevSettings parse(Path path, String text, String environment) {
        var groups = new HashSet<String>();
        groups.add(ROOT);
        for (String group : FIELDS.keySet()) groups.add(ROOT + "." + group);
        for (String group : List.of(EXTRA, "idea", "compose")) groups.add(ROOT + "." + group);
        var values = new TreeMap<String, String>();
        Map<String, Object> declarations;
        try {
            declarations = LiteralDeclarations.read(FILE, text, groups);
        } catch (IllegalArgumentException e) {
            throw new Problem(e.getMessage());
        }
        declarations.forEach((key, value) -> {
            require(!(value instanceof List<?>), FILE + " 字段需要单个值");
            values.put(key.substring(ROOT.length() + 1), value.toString());
        });
        Mode mode;
        try {
            mode = Mode.valueOf(Objects.toString(values.remove("mode"), ""));
        } catch (IllegalArgumentException e) {
            throw new Problem("请在 env.gradle 中填写 mode。新独立库选 NEW，已有团队环境选 IMPORT，迁移原托管目录用 EXISTING。");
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
        require(mode == Mode.IMPORT ? runtime != null && config != null : runtime == null && (config == null || mode == Mode.NEW),
                "IMPORT 需要配套运行文件和快照。只有 NEW 预制材料可单独指定 configDir");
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
        return new DevSettings(mode, runtime, config, idea, confirm, inputs, compose);
    }

    private static Path directory(Path path, String value) {
        return value == null || value.isBlank() ? null : path.getParent().resolve(value).normalize();
    }

    private static String literal(String value) {
        return "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    static String migrate(Map<String, String> input, String mode) {
        var rest = new TreeMap<>(input);
        var out = new StringBuilder("// 由原本机输入迁移。只编辑此文件，保存后运行 Setup。\ningotEnvironment {\n");
        out.append("    mode = ").append(literal(mode)).append('\n');
        new TreeMap<>(FIELDS).forEach((group, fields) -> {
            out.append("    ").append(group).append(" {\n");
            new TreeMap<>(fields).forEach((name, key) -> {
                String value = rest.remove(key);
                out.append("        ").append(name).append(" = ").append(literal(Objects.toString(value, ""))).append('\n');
            });
            out.append("    }\n");
        });
        out.append("    idea {\n        enabled = true\n        configurationType = 'SPRING_BOOT'\n    }\n    overrides {\n");
        rest.forEach((key, value) -> out.append("        ").append(key).append(" = ").append(literal(value)).append('\n'));
        return out.append("    }\n}\n").toString();
    }
}
