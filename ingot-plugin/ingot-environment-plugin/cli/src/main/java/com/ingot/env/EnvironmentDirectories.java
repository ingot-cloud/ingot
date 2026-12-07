package com.ingot.env;

import com.ingot.declarations.LiteralDeclarations;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static com.ingot.env.Formats.*;
import static com.ingot.env.PrivateFiles.OS;

/**
 * <p>相对于检出根目录解析当前环境、检测路径重叠。发布偏好文件只在执行任务时读取。</p>
 * @author jy
 * @since 1.0.0
 */
final class EnvironmentDirectories {
    static final String OPTION = "--env-dir", LOCAL = "local.gradle";
    private static final String RELEASE = "ingotRelease", ENVS = RELEASE + ".environments", OUTPUT = RELEASE + ".output";

    private static String variable(String env) {
        return "INGOT_" + env.toUpperCase(Locale.ROOT) + "_ENV_DIR";
    }

    private static Path path(Path root, Object value, String source) throws IOException {
        require(value instanceof String s && !s.isBlank(), source + " 目录不能为空且须为路径字符串");
        Path input;
        try {
            input = Path.of((String) value);
        } catch (InvalidPathException e) {
            throw new Problem(source + " 路径无效");
        }
        require(input.getRoot() == null || input.isAbsolute(), source + " 请填写完整盘符路径或相对于项目根的路径");
        Path selected = root.resolve(input).normalize();
        OS.safe(selected);
        require(Files.notExists(selected) || Files.isDirectory(selected), source + " 需要目录 " + selected);
        return selected.toFile().getCanonicalFile().toPath();
    }

    private static boolean overlaps(Path a, Path b) {
        return a.startsWith(b) || b.startsWith(a);
    }

    private static Map<String, Object> local(Path root) throws IOException {
        Path local = root.resolve(LOCAL);
        if (Files.notExists(local, LinkOption.NOFOLLOW_LINKS)) return Map.of();
        OS.safe(local);
        try {
            return LiteralDeclarations.release(file(local));
        } catch (IllegalArgumentException e) {
            throw new Problem(e.getMessage());
        }
    }

    static Path resolve(Path root, String env, String override, Map<String, String> variables) throws IOException {
        if (Contract.DEV.equals(env)) {
            require(override == null, "DEV 固定使用 services-env/env.gradle，请移除 " + OPTION);
            return root.resolve("services-env/dev");
        }
        var local = local(root);
        String field = ENVS + "." + env + ".directory";
        String source = LOCAL + " " + field;
        Object selected = local.get(field);
        if (variables.containsKey(variable(env))) {
            source = variable(env);
            selected = variables.get(source);
        }
        if (override != null) {
            source = OPTION;
            selected = override;
        }
        require(selected != null, "请提供 --env-dir、" + variable(env) + " 或填写 " + LOCAL + " 的 " + field);
        Path base = path(root, selected, source);
        require(!overlaps(base, root), source + " 必须为仓库外的独立目录");
        Path output = path(root, local.getOrDefault(OUTPUT + ".directory", "output/releases"), "output.directory");
        require(!overlaps(base, output), "环境目录与发布输出目录重叠");
        String peer = "prod".equals(env) ? "test" : "prod";
        Object other = variables.containsKey(variable(peer)) ? variables.get(variable(peer)) : local.get(ENVS + "." + peer + ".directory");
        if (other instanceof String value && !value.isBlank()) {
            // 比较已声明位置，无需其他环境已挂载、已准备或可读。
            Path peerPath = root.resolve(value).normalize().toFile().getCanonicalFile().toPath();
            require(!overlaps(base, peerPath), "TEST 与 PROD 目录重叠");
        }
        System.out.println(env.toUpperCase(Locale.ROOT) + " 环境目录 " + base + "（来自 " + source + "）");
        return base;
    }
}
