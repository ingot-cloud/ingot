package com.ingot.plugin.environment;

import java.io.File;
import java.util.List;
import java.util.Locale;
import javax.inject.Inject;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.tasks.TaskAction;
import org.gradle.process.ExecOperations;

/**
 * <p>在根项目注册显式的三环境准备、初始化、检查和脱敏盘点任务。仅子进程在执行时读取本地材料。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class EnvironmentPlugin implements Plugin<Project> {
    /**
     * 注册任务，普通同步和编译不触发环境准备。
     */
    @Override
    public void apply(Project project) {
        for (String env : List.of("dev", "test", "prod")) {
            String suffix = env.substring(0, 1).toUpperCase(Locale.ROOT) + env.substring(1);
            register(project, "ingotSetup" + suffix, "准备并检查 " + suffix + " 环境", "setup", env, true);
            register(project, "ingotInit" + suffix, "初始化 " + suffix + " 所选数据库、Nacos 或账本", "init", env, true);
            register(project, "ingotSecrets" + suffix, "查看 " + suffix + " 密钥健康及操作建议", "secrets", env, true);
            register(project, "ingotSecretsInventory" + suffix, "只读盘点 " + suffix + " 环境凭据", "inventory", env, false);
            for (String action : List.of("Plan", "Rotate", "Revoke", "Status", "Resume", "Retire", "Restore", "Publish", "Bootstrap")) {
                register(project, "ingotSecrets" + action + suffix, "密钥操作 " + action + " " + suffix,
                        action.toLowerCase(Locale.ROOT), env, false);
            }
            // Setup 已包含检查。只读检查留给脚本和排查使用，不占常用分组。
            register(project, "ingotCheck" + suffix, "只读检查 " + suffix + " 环境", "check", env, false);
        }
    }

    private void register(Project project, String name, String description, String action, String env, boolean common) {
        var tools = project.getGradle().includedBuild("ingot-environment-plugin");
        var libs = new File(tools.getProjectDir(), "cli/build/install/cli/lib");
        project.getTasks().register(name, EnvironmentTask.class, task -> {
            if (common) task.setGroup("ingot");
            task.setDescription(description);
            task.dependsOn(tools.task(":cli:installDist"));
            task.root = project.getRootDir();
            task.libs = libs;
            task.env = env;
            task.action = action;
            task.doNotTrackState("每次检查本机私有状态");
            task.notCompatibleWithConfigurationCache("本机环境及进程参数不得持久化");
        });
    }

    /**
     * <p>执行时才创建进程，任务配置只保留公开路径和命令名。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    public abstract static class EnvironmentTask extends DefaultTask {
        private File root;
        private File libs;
        private String env;
        private String action;

        /**
         * 由 Gradle 提供进程执行服务。
         */
        @Inject
        protected abstract ExecOperations getProcesses();

        /**
         * 在独立 JVM 中运行 CLI，失败时将退出状态传回 Gradle。
         */
        @TaskAction
        public void prepare() {
            if (getProject().getProviders().gradleProperty("ingotEnvDir").isPresent())
                throw new GradleException("-PingotEnvDir 已停用。请改用 -PingotEnvRoot=<环境根目录>，其下固定 test、prod 子目录");
            String directory = getProject().getProviders().gradleProperty("ingotEnvRoot").getOrNull();
            getProcesses().exec(spec -> {
                spec.workingDir(root);
                spec.executable(new File(System.getProperty("java.home"), "bin/java"));
                spec.args("-cp", new File(libs, "*").getPath(), "com.ingot.env.Main", root.getAbsolutePath());
                spec.args(action, "--env", env);
                if ("secrets".equals(action)) spec.args("--report");
                if (directory != null && !"dev".equals(env) && List.of("setup", "init", "check", "inventory", "secrets").contains(action)) spec.args("--env-root", directory);
            });
        }
    }
}
