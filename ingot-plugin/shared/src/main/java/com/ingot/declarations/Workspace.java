package com.ingot.declarations;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * <p>环境 CLI、镜像插件和发布插件共用的位置约定。每个环境一个 env.gradle：
 * DEV 在 services-env，TEST 和 PROD 在环境根目录的同名子目录。</p>
 * @author jy
 * @since 1.0.0
 */
public final class Workspace {
    public static final String LOCAL = "local.gradle", FILE = "env.gradle";
    public static final String OPTION = "--env-root", PROPERTY = "ingotEnvRoot", VARIABLE = "INGOT_ENV_ROOT";
    public static final String DEFAULT_ROOT = "../ingot-env", DEFAULT_OUTPUT = "output/releases";
    public static final List<String> BASE_SERVICES = List.of("auth", "bff", "gateway", "iam", "member", "security", "file");
    public static final String AUDIT = "audit", AUDIT_MODE = "AUDIT_MODE";
    /** 环境和交付未设置 AUDIT_MODE 时采用本地审计。 */
    public static final String DEFAULT_AUDIT_MODE = "LOCAL";
    /** Nacos 只引用公共环境变量，避免在快照里另设部署范围。 */
    public static final String AUDIT_MODE_REFERENCE = "${" + AUDIT_MODE + ":" + DEFAULT_AUDIT_MODE + "}";
    public static final List<String> SERVICES = java.util.stream.Stream.concat(BASE_SERVICES.stream(),
            java.util.stream.Stream.of(AUDIT)).toList();

    /** 镜像、交付和环境插件共用一个服务范围。 */
    public static List<String> services(String auditMode) {
        return switch (auditMode) {
            case DEFAULT_AUDIT_MODE, "OFF" -> BASE_SERVICES;
            case "CENTRAL" -> SERVICES;
            default -> throw new IllegalArgumentException("AUDIT_MODE 仅支持 OFF、LOCAL、CENTRAL");
        };
    }

    public static final List<String> MIDDLEWARE = List.of("mysql", "redis", "minio", "nacos", "xxl-job");
    public static final List<String> PLATFORMS = List.of("linux/amd64", "linux/arm64");
    private static final String ROOT_FIELD = "ingotLocal.environmentRoot", OUTPUT_FIELD = "ingotLocal.releaseOutput";
    private static final String RELEASE = "ingotEnvironment.release.";
    private static final Pattern LEGACY = Pattern.compile("(?m)^\\s*ingotRelease\\b");
    private static final Set<String> TOP = Set.of("platform", "registry", "immutableTags", "basePackage", "basePackageSha256");
    private static final Set<String> DELIVERY = Set.of("services", "middleware", "mode", "customer", "batch",
            "webBundle", "webSha256", "platformDist", "tenantDist", "frontendTrust", "proxyDir", "platformVersion", "tenantVersion", "middlewareDir",
            "includeEnvironment", "encryptionMode", "recipientFile", "passphraseFile");

    private Workspace() {}

    /**
     * 环境根目录的解析结果。
     * @param path 规范化后的实际位置
     * @param declared 解析链接前的位置，供调用方检查链接
     * @param source 取值来源，用于提示
     */
    public record Root(Path path, Path declared, String source) {}

    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }

    private static boolean overlaps(Path a, Path b) {
        return a.startsWith(b) || b.startsWith(a);
    }

    private static Path canonical(Path path) throws IOException {
        return path.toFile().getCanonicalFile().toPath();
    }

    private static Path directory(Path repo, Object value, String source) {
        require(value instanceof String text && !text.isBlank(), source + " 需要非空的路径字符串");
        Path input;
        try {
            input = Path.of((String) value);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException(source + " 路径无效");
        }
        require(input.getRoot() == null || input.isAbsolute(), source + " 请填写完整盘符路径或相对于项目根的路径");
        return repo.resolve(input).normalize();
    }

    /** 读取仓库根的 local.gradle。文件可以不存在；旧分组给出迁移提示。 */
    public static Map<String, Object> local(Path repo) throws IOException {
        Path file = repo.resolve(LOCAL);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return Map.of();
        require(!Files.isSymbolicLink(file), LOCAL + " 不能为链接");
        String text = Files.readString(file);
        require(!LEGACY.matcher(text).find(), LOCAL + " 的 ingotRelease 已停用。请把 environments.<环境> 下的选项移到该环境 "
                + FILE + " 的 release 分组；directory 改为 ingotLocal.environmentRoot，其下固定 test、prod 子目录；"
                + "output.directory 改为 ingotLocal.releaseOutput。写法见 local.gradle.example");
        var values = LiteralDeclarations.local(text);
        for (String key : values.keySet())
            require(Set.of(ROOT_FIELD, OUTPUT_FIELD).contains(key), LOCAL + " 只接受 environmentRoot 和 releaseOutput");
        return values;
    }

    /** 旧的按环境目录变量出现时停止，避免静默使用另一个位置。 */
    public static void legacy(Map<String, String> variables) {
        for (String env : List.of("TEST", "PROD"))
            require(!variables.containsKey("INGOT_" + env + "_ENV_DIR"), "INGOT_" + env + "_ENV_DIR 已停用。请改用 "
                    + VARIABLE + " 指向环境根目录，其下固定 test、prod 子目录");
    }

    /** 发布输出目录。override 为单次参数，缺省读 local.gradle，再缺省为 output/releases。 */
    public static Path output(Path repo, Object override, Map<String, Object> local) throws IOException {
        Object value = override != null ? override : local.getOrDefault(OUTPUT_FIELD, DEFAULT_OUTPUT);
        Path output = canonical(directory(repo, value, "发布输出目录"));
        Path root = canonical(repo);
        require(!root.startsWith(output), "发布输出不能是检出根或其父目录");
        for (String inner : List.of(".git", ".gradle", "services-env"))
            require(!output.startsWith(root.resolve(inner)), "发布输出与仓库内部状态或环境材料重叠");
        return output;
    }

    /** 环境根目录。优先级为单次参数、环境变量、local.gradle、默认的仓库同级目录。 */
    public static Root environmentRoot(Path repo, String override, Map<String, String> variables,
                                       Map<String, Object> local) throws IOException {
        legacy(variables);
        String source = "默认位置";
        Object selected = DEFAULT_ROOT;
        if (local.containsKey(ROOT_FIELD)) {
            source = LOCAL + " environmentRoot";
            selected = local.get(ROOT_FIELD);
        }
        if (variables.containsKey(VARIABLE)) {
            source = VARIABLE;
            selected = variables.get(VARIABLE);
        }
        if (override != null) {
            source = OPTION;
            selected = override;
        }
        Path declared = directory(repo, selected, source);
        require(Files.notExists(declared) || Files.isDirectory(declared), source + " 需要目录 " + declared);
        Path path = canonical(declared);
        require(!overlaps(path, canonical(repo)), "环境根目录必须在仓库之外（" + source + " " + path + "）");
        require(!overlaps(path, output(repo, null, local)), "环境根目录与发布输出目录重叠");
        return new Root(path, declared, source);
    }

    /** 某环境的托管目录。DEV 固定在仓库内。 */
    public static Path environmentDirectory(Path repo, String env, Path root) {
        return "dev".equals(env) ? repo.resolve("services-env/dev") : root.resolve(env);
    }

    /** 某环境的配置文件。DEV 固定为 services-env/env.gradle。 */
    public static Path environmentFile(Path repo, String env, Path root) {
        return "dev".equals(env) ? repo.resolve("services-env").resolve(FILE) : root.resolve(env).resolve(FILE);
    }

    /** 读取环境文件的 release 分组。文件不存在时返回空，由调用方使用缺省值。 */
    public static Map<String, Object> release(String env, Path file) throws IOException {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return Map.of();
        require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), file + " 需要普通文件，不能为链接");
        var declarations = LiteralDeclarations.read(FILE, Files.readString(file), LiteralDeclarations.environmentGroups());
        var options = release(env, declarations);
        String mode = (String) options.get("auditMode");
        if (mode == null && "IMPORT".equals(declarations.get("ingotEnvironment.mode"))) {
            // 接管未显式设置模式时，沿用 Setup 从导入材料生成的公开模式。
            Path base = "dev".equals(env) ? file.resolveSibling("dev") : file.getParent();
            Path common = base.resolve("runtime/common.env");
            require(Files.isRegularFile(common, LinkOption.NOFOLLOW_LINKS), "接管环境请先运行 Setup 和 Check");
            try (var lines = Files.lines(common)) {
                mode = lines.filter(line -> line.startsWith(AUDIT_MODE + "="))
                        .map(line -> line.substring(AUDIT_MODE.length() + 1)).findFirst().orElse(DEFAULT_AUDIT_MODE);
            }
            services(mode);
            options.put("auditMode", mode);
        }
        return options;
    }

    /** 从已解析的声明中取出并校验 release 分组，键去掉公共前缀。 */
    public static Map<String, Object> release(String env, Map<String, Object> declarations) {
        var result = new TreeMap<String, Object>();
        String overrides = "ingotEnvironment.overrides.";
        require(declarations.keySet().stream().noneMatch(k -> k.startsWith(overrides)
                && (k.contains("__AUDIT_") || k.contains("INGOT_AUDIT_"))), "审计参数必须统一配置");
        Object mode = declarations.get(overrides + AUDIT_MODE);
        if (mode != null) {
            services(mode.toString());
            result.put("auditMode", mode.toString());
        }
        declarations.forEach((key, value) -> {
            if (!key.startsWith(RELEASE)) return;
            String name = key.substring(RELEASE.length());
            boolean list = value instanceof List<?>;
            if (name.startsWith("platforms.")) {
                require(SERVICES.contains(name.substring("platforms.".length())), "release.platforms 含未知服务");
                require(PLATFORMS.contains(value), "release.platforms 仅支持 linux/amd64 或 linux/arm64");
            } else if (name.startsWith("delivery.")) {
                String field = name.substring("delivery.".length());
                require(!"dev".equals(env), "release.delivery 用于 TEST 和 PROD");
                require(DELIVERY.contains(field), "release.delivery 中有未定义字段 " + field + "，请对照模板检查");
                require(!list || Set.of("services", "middleware").contains(field), "release.delivery." + field + " 需要单个值");
            } else {
                require(TOP.contains(name), "release 中有未定义字段 " + name + "，请对照模板检查");
                require(!list, "release." + name + " 需要单个值");
                require(!"dev".equals(env) || !name.startsWith("basePackage"), "release.basePackage 用于 TEST 和 PROD");
                if ("platform".equals(name))
                    require(PLATFORMS.contains(value), "release.platform 仅支持 linux/amd64 或 linux/arm64");
            }
            result.put(name, value);
        });
        return result;
    }
}
