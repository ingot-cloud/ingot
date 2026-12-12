package com.ingot.env;

import com.ingot.declarations.Workspace;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static com.ingot.env.Formats.*;
import static com.ingot.env.PrivateFiles.OS;

/**
 * <p>按项目根解析当前环境的托管目录。TEST 和 PROD 位于环境根目录的同名子目录，
 * 环境根目录缺省为仓库同级的 ingot-env。</p>
 * @author jy
 * @since 1.0.0
 */
final class EnvironmentDirectories {
    static final String OPTION = Workspace.OPTION, LEGACY_OPTION = "--env-dir";

    private EnvironmentDirectories() {}

    static Path resolve(Path root, String env, String override, Map<String, String> variables) throws IOException {
        return resolve(root, env, override, variables, false);
    }

    static Path resolve(Path root, String env, String override, Map<String, String> variables, boolean quiet) throws IOException {
        if (Contract.DEV.equals(env)) {
            require(override == null, "DEV 固定使用 services-env/env.gradle，请移除 " + OPTION);
            return Workspace.environmentDirectory(root, env, null);
        }
        Workspace.Root selected;
        try {
            selected = Workspace.environmentRoot(root, override, variables, Workspace.local(root));
        } catch (IllegalArgumentException e) {
            throw new Problem(e.getMessage());
        }
        Path declared = Workspace.environmentDirectory(root, env, selected.declared());
        OS.safe(declared);
        require(Files.notExists(declared) || Files.isDirectory(declared), "环境目录需要目录 " + declared);
        Path base = Workspace.environmentDirectory(root, env, selected.path());
        if (!quiet) System.out.println(env.toUpperCase(Locale.ROOT) + " 环境目录 " + base + "（环境根目录来自 " + selected.source() + "）");
        return base;
    }
}
