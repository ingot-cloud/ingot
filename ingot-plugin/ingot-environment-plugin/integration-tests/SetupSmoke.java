import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * <p>在含中文和空格的临时检出中运行真实 Wrapper、平台脚本与 Gradle 插件。只复制公开模板。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class SetupSmoke {
    private static final Path ROOT = Path.of("").toAbsolutePath();
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    private static final String DEV = "services-env/dev/";
    private static final String INPUT = DEV + "inputs.env";
    private static final String MATERIAL = DEV + "secrets.json";
    private static final String VALUE = "synthetic-$value!#%";
    private static final String CONFIG = "services-env/env.gradle";
    private static final String DATA = """
            ingotEnvironment {
                mode = 'NEW'
                nacos { username = 'test'; password = '%s' }
                redis { password = 'redis' }
                mysql { username = 'db'; password = 'example' }
                minio { accessKey = 'sample'; secretKey = 'sample' }
            }
            """.formatted(VALUE).replace("\n", "\r\n");
    private static final String CUSTOM_DATABASES = "iamDatabase = 'fixture_iam'; authDatabase = 'fixture_auth'; "
            + "memberDatabase = 'fixture_member'; securityDatabase = 'fixture_security'";
    private static final String SETUP = "ingotSetupDev", CHECK = "ingotCheckDev";

    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static void copy(Path root, Path file) throws IOException {
        Path target = root.resolve(ROOT.relativize(file));
        Files.createDirectories(target.getParent());
        Files.copy(file, target, StandardCopyOption.COPY_ATTRIBUTES);
    }

    private static Path checkout(Path parent, String name) throws Exception {
        Path root = Files.createDirectory(parent.resolve(name));
        for (String path : List.of(".gitignore", "gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar",
                "gradle/wrapper/gradle-wrapper.properties", "services-env/setup.sh", "services-env/setup.bat",
                "services-env/env.gradle.example"))
            copy(root, ROOT.resolve(path));
        Path plugin = ROOT.resolve("ingot-plugin/ingot-environment-plugin");
        for (String path : List.of("settings.gradle", "build.gradle", "cli/build.gradle"))
            copy(root, plugin.resolve(path));
        for (Path dir : List.of(plugin.resolve("src"), plugin.resolve("cli/src"), ROOT.resolve("ingot-plugin/shared/src"),
                ROOT.resolve("nacos/DEV_GROUP"),
                ROOT.resolve("nacos/TEST_GROUP"), ROOT.resolve("nacos/PROD_GROUP"))) {
            try (var stream = Files.walk(dir)) {
                for (Path p : stream.filter(Files::isRegularFile).toList())
                    if (p.toString().endsWith(".java") || p.toString().endsWith(".yml")) copy(root, p);
            }
        }
        for (String size : List.of("4c8g", "8c16g", "16c32g"))
            copy(root, ROOT.resolve("deploy/services/env-templates/env." + size + ".template"));
        for (String s : List.of("auth", "iam", "member", "security", "gateway", "bff")) {
            Path module = ROOT.resolve("ingot-service/ingot-" + s);
            if (!Set.of("gateway", "bff").contains(s)) module = module.resolve("ingot-" + s + "-provider");
            for (String file : List.of("application.yml", "application-dev.yml", "application-test.yml", "application-prod.yml"))
                copy(root, module.resolve("src/main/resources").resolve(file));
        }
        Files.writeString(root.resolve("settings.gradle"),
                "pluginManagement { includeBuild('ingot-plugin/ingot-environment-plugin') }\nrootProject.name = 'ingot'\n");
        Files.writeString(root.resolve("build.gradle"), "plugins { id 'com.ingot.plugin.environment' }\n");
        if (Files.exists(ROOT.resolve(".git"))) run(root, true, "git", "init", "-q");
        return root;
    }

    private static String run(Path root, boolean success, String... args) throws Exception {
        var cmd = new ArrayList<String>();
        if (WINDOWS && args[0].endsWith(".bat")) cmd.addAll(List.of("cmd.exe", "/d", "/c"));
        cmd.addAll(List.of(args));
        Path log = Files.createTempFile(root.getParent(), "smoke-", ".log");
        var builder = new ProcessBuilder(cmd).directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().remove("INGOT_TEST_ENV_DIR");
        builder.environment().remove("INGOT_PROD_ENV_DIR");
        builder.environment().remove("IAM_DATABASE");
        builder.environment().remove("INGOT_SERVICE_ENV_DIR");
        Process p = builder.start();
        p.getOutputStream().close();
        if (!p.waitFor(240, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("command timeout " + cmd);
        }
        String out = new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
        require(!out.contains(VALUE) && !out.contains("BEGIN PRIVATE KEY"), "unexpected material in output");
        require((p.exitValue() == 0) == success, "unexpected exit " + p.exitValue() + " " + cmd
                + " " + out.lines().filter(l -> l.contains("Exception") || l.startsWith("> ") || l.contains("FAILED") || l.contains("[未完成]") || l.startsWith("请"))
                .limit(5).toList());
        return out;
    }

    private static String gradle(Path root, boolean ok, String task) throws Exception {
        return run(root, ok, WINDOWS ? "gradlew.bat" : "./gradlew", "--console=plain", "-q", task);
    }

    private static void checkCli(Path root, boolean ok) throws Exception {
        run(root.resolve("services-env"), ok, WINDOWS ? "setup.bat" : "./setup.sh", "check", "--env", "dev");
    }

    private static void checkDatabaseDefaults(Path base, String group) throws IOException {
        for (String service : List.of("auth", "member", "security"))
            require(Files.readString(base.resolve("nacos/" + group + "/in-service-" + service + ".yml"))
                    .contains("${MYSQL_DATABASE:ingot_" + service + "}"), "missing JDBC default for " + service);
        require(Files.readString(base.resolve("runtime/iam.env")).contains("IAM_DATABASE=ingot_iam"),
                "missing IAM database default");
    }

    private static void checkCustomDatabases(Path base) throws IOException {
        for (String service : List.of("auth", "member", "security"))
            require(Files.readString(base.resolve("runtime/" + service + ".env"))
                    .contains("MYSQL_DATABASE=fixture_" + service), "incorrect custom database for " + service);
        require(Files.readString(base.resolve("runtime/iam.env")).contains("IAM_DATABASE=fixture_iam"),
                "incorrect custom IAM database");
    }

    private static void releaseEnvironments(Path parent, Path root) throws Exception {
        String script = WINDOWS ? "setup.bat" : "./setup.sh";
        String wrapper = WINDOWS ? "gradlew.bat" : "./gradlew";
        Path base = parent.resolve("客户 TEST");
        Path local = root.resolve("local.gradle");
        Files.writeString(local, "ingotRelease { environments { test { directory = '../客户 TEST' } } }");
        require(gradle(root, false, "ingotCheckTest").contains("ingotSetupTest"), "Check must guide setup");
        require(Files.notExists(base), "read-only check created external directory");
        require(gradle(root, false, "ingotSetupTest").contains("待填写"), "missing TEST template guidance");
        Path config = base.resolve("env.gradle");
        String release = DATA.replace("nacos {", "nacos { serverAddr = 'fixture:8848';")
                .replace("redis {", "compose { resourceProfile = '8c16g'; GATEWAY_PORT = 7981 }; redis {");
        Files.writeString(config, release);
        Path from = root.resolve("services-env");
        run(from, true, script, "setup", "--env", "test", "--env-dir", "../客户 TEST");
        String stable = Files.readString(base.resolve("secrets.json"));
        require(Files.readString(base.resolve("compose.env")).contains("GATEWAY_PORT=7981"), "compose override");
        require(Files.readString(base.resolve("compose.env")).contains("IAM_DATABASE=ingot_iam"), "compose IAM default");
        checkDatabaseDefaults(base, "TEST_GROUP");
        gradle(root, true, "ingotCheckTest");
        Path prod = parent.resolve("客户 PROD");
        String override = "-PingotEnvDir=../客户 PROD";
        run(root, false, wrapper, "-q", "ingotSetupProd", override);
        Files.writeString(prod.resolve("env.gradle"), release.replace("mysql {", "mysql { " + CUSTOM_DATABASES + ";"));
        run(root, true, wrapper, "-q", "ingotSetupProd", override);
        run(from, true, script, "check", "--env", "prod", "--env-dir", "../客户 PROD");
        require(!stable.equals(Files.readString(prod.resolve("secrets.json"))), "independent materials");
        require(Files.readString(prod.resolve("compose.env")).contains("IAM_DATABASE=fixture_iam"), "compose custom IAM database");
        checkCustomDatabases(prod);
        String error = run(root, false, wrapper, "-q", "ingotSetupTest", "ingotSetupProd", override);
        require(error.contains("单一环境"), "ambiguous directory accepted");
        require(run(from, false, script, "check", "--env", "test", "--root", "../legacy").contains("--env-dir"),
                "missing migration guidance");
        gradle(root, true, "ingotSetupTest");
        require(stable.equals(Files.readString(base.resolve("secrets.json"))), "repeat changed TEST material");
        Path imported = parent.resolve("团队 TEST");
        run(from, false, script, "setup", "--env", "test", "--env-dir", "../团队 TEST");
        Files.writeString(imported.resolve("env.gradle"), "ingotEnvironment { mode = 'IMPORT'; importDir = '../客户 TEST' }");
        run(from, true, script, "setup", "--env", "test", "--env-dir", "../团队 TEST");
        require(Files.mismatch(base.resolve("runtime/auth.env"), imported.resolve("runtime/auth.env")) == -1,
                "IMPORT changed Auth runtime");
        String alternate = System.getProperty("ingot.test.secondVolume");
        if (alternate != null) {
            Path volume = Path.of(alternate).toRealPath();
            require(!Files.getFileStore(root).equals(Files.getFileStore(volume)), "second volume must be a different filesystem");
            Path other = Files.createTempDirectory(volume, "ingot-p1-");
            try {
                Path target = other.resolve("客户环境");
                run(from, false, script, "setup", "--env", "test", "--env-dir", target.toString());
                Files.writeString(target.resolve("env.gradle"), release);
                run(root, true, wrapper, "-q", "ingotSetupTest", "-PingotEnvDir=" + target);
                run(from, true, script, "check", "--env", "test", "--env-dir", target.toString());
                System.out.println("PASS external filesystem via script and Gradle");
            } finally {
                deleteFixture(other);
            }
        }
        System.out.println("PASS TEST/PROD Gradle + script, direct directories, NEW, IMPORT, compose, read-only, multi-environment guard");
    }

    private static void exercise(Path parent) throws Exception {
        Path first = checkout(parent, "独立 DEV");
        gradle(first, true, "help");
        require(Files.notExists(first.resolve(DEV)), "ordinary Gradle invocation wrote DEV");
        require(gradle(first, false, CHECK).contains("ingotSetupDev"), "missing setup guidance");
        require(Files.notExists(first.resolve(DEV)), "check created DEV");
        gradle(first, false, SETUP);
        require(Files.isRegularFile(first.resolve(CONFIG)) && Files.notExists(first.resolve(INPUT)), "initial template");
        Files.writeString(first.resolve(CONFIG), "invalid local configuration");
        gradle(first, true, "help");
        require(Files.notExists(first.resolve(INPUT)), "ordinary Gradle invocation processed private configuration");
        Files.writeString(first.resolve(CONFIG), "\uFEFF" + DATA);
        gradle(first, true, SETUP);
        String stable = Files.readString(first.resolve(MATERIAL));
        checkDatabaseDefaults(first.resolve(DEV), "DEV_GROUP");
        checkCli(first, true);
        run(first.resolve("services-env"), true, WINDOWS ? "setup.bat" : "./setup.sh");
        gradle(first, true, SETUP);
        require(stable.equals(Files.readString(first.resolve(MATERIAL))), "material changed on repeat");
        Files.writeString(first.resolve(CONFIG), DATA.replace("mysql {", "mysql { " + CUSTOM_DATABASES + ";"));
        gradle(first, true, SETUP);
        checkCustomDatabases(first.resolve(DEV));
        Files.writeString(first.resolve(CONFIG), DATA);
        gradle(first, true, SETUP);
        checkCli(first, true);
        checkCustomDatabases(first.resolve(DEV));
        require(stable.equals(Files.readString(first.resolve(MATERIAL))), "database selection changed instance material");
        Path second = checkout(parent, "团队 DEV");
        String script = WINDOWS ? "services-env\\setup.bat" : "./services-env/setup.sh";
        run(second, false, script);
        String folder = first.resolve(DEV).toString().replace('\\', '/').replace("'", "\\'");
        Files.writeString(second.resolve(CONFIG), "ingotEnvironment { mode = 'IMPORT'; importDir = '" + folder + "' }\r\n");
        run(second, true, script);
        gradle(second, true, CHECK);
        checkCli(second, true);
        require(Files.readString(second.resolve(INPUT)).contains("IAM_DATABASE=fixture_iam"), "missing generated input");
        checkCustomDatabases(second.resolve(DEV));
        Path idea = Path.of(".idea/runConfigurations");
        try (var files = Files.list(second.resolve(idea))) {
            var configs = files.filter(p -> p.toString().endsWith(".xml")).toList();
            require(configs.size() == 6, "expected six independent configurations");
            require(Files.readString(configs.getFirst()).contains("SpringBootApplicationConfigurationType"), "Spring Boot");
            for (Path config : configs)
                require(Files.mismatch(first.resolve(idea).resolve(config.getFileName()), config) == -1,
                        "different IDE output");
        }
        Path custom = second.resolve(idea).resolve("mine.xml");
        Files.writeString(custom, "<configuration name=\"Mine\"/>");
        gradle(second, true, SETUP);
        require(Files.exists(custom), "custom configuration removed");
        Files.writeString(second.resolve(idea).resolve("Ingot_DEV_auth.xml"), "edited");
        checkCli(second, false);
        gradle(second, false, SETUP);
        releaseEnvironments(parent, first);
        System.out.println("PASS " + System.getProperty("os.name") + " wrapper, CLI, env.gradle, import, repeat, conflict");
    }

    /**
     * 从仓库根目录执行，结束后清理本次创建的隔离目录。
     */
    public static void main(String[] args) throws Exception {
        Path parent = Files.createTempDirectory("ingot-setup-").toRealPath();
        try {
            exercise(parent);
        } finally {
            deleteFixture(parent);
        }
    }

    private static void deleteFixture(Path directory) throws IOException {
        try (var files = Files.walk(directory)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
