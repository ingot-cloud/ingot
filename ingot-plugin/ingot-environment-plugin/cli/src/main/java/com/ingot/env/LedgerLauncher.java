package com.ingot.env;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.ingot.env.Formats.require;

/**
 * <p>用已生成的密钥调用 Auth 模块里的账本维护入口。秘密只放在子进程环境中。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class LedgerLauncher {
    private LedgerLauncher() {
    }

    /**
     * 依次执行给出的维护动作。Gradle 不进入守护进程，避免秘密留在旧进程里。
     */
    static void maintain(Path root, Map<String, String> environment, List<String> operations) throws Exception {
        for (String operation : operations) {
            require(operation.equals("initialize") || operation.equals("promote"), "未知账本动作");
            var command = new ArrayList<String>();
            boolean windows = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win");
            if (windows) command.addAll(List.of("cmd.exe", "/d", "/c", "gradlew.bat"));
            else command.add(root.resolve("gradlew").toString());
            command.addAll(List.of(":ingot-service:ingot-auth:ingot-auth-provider:ledgerMaintain",
                    "-Pledger.operation=" + operation, "--no-daemon", "--no-configuration-cache", "--console=plain"));
            var process = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true);
            process.environment().putAll(environment);
            Process running = process.start();
            running.getInputStream().transferTo(System.out);
            require(running.waitFor() == 0, "账本维护失败，权威状态未改变");
            System.out.println("账本 " + operation + " 已完成");
        }
    }
}
