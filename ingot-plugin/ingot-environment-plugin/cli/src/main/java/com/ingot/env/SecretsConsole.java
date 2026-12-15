package com.ingot.env;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Formats.*;
import static com.ingot.env.PrivateFiles.OS;

/**
 * <p>环境检查、个人自动化和终端向导共用同一份本地盘点。报告模式不读标准输入。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class SecretsConsole {
    static final String SETTINGS = ".secrets-automation.json";
    private static final String AUTO_BACKUP = "autoBackup", AUTO_RENEW = "autoRenew";
    private static final String HOME = "INGOT_SECRETS_HOME", CHECKPOINT = "INGOT_SECRETS_CHECKPOINT";
    private static final String H2 = "h2", EXPIRES = "expiresAt", GENERATION = "generation";
    private static final String LEDGER_REPORT = "ledger", RENEW = "renew", BACKUP = "backup";
    private static final String ENVIRONMENT = "environment";
    private static final String NODE = "INGOT_SECRETS_NODE", H2_CONFIG = "INGOT_H2_CONFIG";
    private static final String SCRIPT = "services-env/secrets_ops.py";
    private static final long DAY = 86400L, WEEK = DAY * 7;
    private final Store store;
    private final String env;
    private final Path config;
    private final SecretBackup backup;
    private String instance;

    SecretsConsole(Store store, String env, Path config) {
        this.store = store;
        this.env = env;
        this.config = config;
        backup = new SecretBackup(store, env);
    }

    static boolean managed() {
        return System.getenv().keySet().stream().anyMatch(name -> name.equals(HOME) || name.equals(CHECKPOINT)
                || name.equals(H2_CONFIG) || name.equals(NODE) || name.equals("INGOT_SIGNING_KEY") || name.startsWith("INGOT_TRUST_"));
    }

    static boolean personal(Store store, DevSettings settings) {
        return store.dev && settings.mode() == DevSettings.Mode.NEW && settings.config() == null && !managed();
    }

    private static Map<String, Object> preferences(Store store, String env, Map<String, Object> material) throws IOException {
        String text = OS.read(store.base.resolve(SETTINGS));
        if (text == null) return Map.of();
        var prefs = json(text);
        require(env.equals(prefs.get(ENVIRONMENT)) && material.get(INCARNATION) != null
                && material.get(INCARNATION).equals(prefs.get(INCARNATION)),
                "自动化设置与本机实例不匹配，请核对原环境");
        return prefs;
    }

    static boolean autoRenew(Store store, Map<String, Object> material) throws IOException {
        return Boolean.TRUE.equals(preferences(store, DEV, material).get(AUTO_RENEW));
    }

    private Map<String, Object> inventory() throws Exception {
        return json(new Preparation(store, env).inventory(config));
    }

    void afterSetup(Preparation preparation) throws Exception {
        if (preparation.renewed()) renewalNotice();
        var report = inventory();
        var prefs = preferences(store, env, report);
        if (Boolean.TRUE.equals(prefs.get(AUTO_BACKUP))) {
            try {
                backup.save(config, prefs, true);
            } catch (Exception error) {
                throw new Problem("本地准备已完成，自动备份失败。请核对 ingot-age、收件人和私有目录后重试。本次不继续初始化。");
            }
        }
        summary(report, prefs);
    }

    private void summary(Map<String, Object> report, Map<String, Object> prefs) throws Exception {
        var transport = map(report.get(H2));
        Instant end = Instant.parse((String) transport.get(EXPIRES));
        long seconds = Duration.between(Instant.now(), end).getSeconds();
        String warning = seconds <= DAY ? "紧急" : seconds <= WEEK ? "即将到期" : "有效";
        String remaining = seconds >= DAY ? seconds / DAY + " 天" : Math.max(0, seconds / 3600) + " 小时";
        System.out.printf("密钥健康 · %s · %s · 本机材料已核验%n", env.toUpperCase(Locale.ROOT), report.get("mode"));
        System.out.printf("账本写入版本 %s  |  h2 %s  第 %s 代  [%s] 剩余 %s，到期 %s%n",
                map(report.get(LEDGER_REPORT)).get(CURRENT_KEY), transport.get(ACTIVE_KID), transport.get(GENERATION),
                warning, remaining, end.atZone(ZoneId.systemDefault()).toOffsetDateTime());
        var fields = map(report.get(FieldKeyRings.REPORT));
        for (String domain : FieldKeyRings.DOMAINS) {
            var ring = map(fields.get(domain));
            var versions = strings(ring.get("versions"));
            System.out.printf("数据库字段 %s  |  文件活动版 %s %s  |  共 %d 版  |  索引 %s %s%n",
                    domain, ring.get("active"), versions.get(ring.get("active")), versions.size(),
                    ring.get("indexId"), ring.get("indexSuite"));
        }
        boolean renew = Boolean.TRUE.equals(prefs.get(AUTO_RENEW)) && !managed() && store.dev;
        System.out.printf("最近备份 %s  |  自动备份 %s  |  个人自动续签 %s%n",
                backup.latest(config, prefs), enabled(prefs.get(AUTO_BACKUP)), enabled(renew));
        if (seconds <= WEEK) System.out.println("建议尽快续签高世代清单并核对实际投递，过期将拒绝新加密请求。");
        if (!prefs.containsKey(SecretBackup.DIRECTORY)) System.out.println("建议在终端向导中配置首次加密备份。");
        if (managed()) System.out.println("受管环境请另核对签发进度和业务回执。");
        System.out.println("终端向导  services-env/setup." + (File.separatorChar == '/' ? "sh" : "bat") + " secrets --env " + env);
    }

    private static String enabled(Object setting) {
        return Boolean.TRUE.equals(setting) ? "开" : "关";
    }

    private void renewalNotice() {
        System.out.println("[已续签] 仅更新本地 h2 清单，未换钥。请按原流程交付 Nacos 快照并核对 BFF、IAM、Member。");
    }

    private void status(boolean detail) throws Exception {
        try (var ignored = store.session(true)) {
            var report = inventory();
            instance = (String) report.get(INCARNATION);
            if (detail) System.out.print(dump(report));
            else summary(report, preferences(store, env, report));
        } catch (Exception error) {
            throw new Problem("本机材料未通过盘点。请执行 check --env " + env
                    + " 核对来源、签名和有效期。独立 DEV 过期可用原根续签，缺失材料应隔离恢复。");
        }
        if (!detail && System.getenv(HOME) != null) operations("summary");
    }

    private void operations(String action) throws Exception {
        String python = File.separatorChar == '/' ? "python3" : "python";
        var command = new ProcessBuilder(python, "-B", store.root.resolve(SCRIPT).toString(), action, "--env", env);
        if (instance != null) command.environment().put("INGOT_EXPECTED_INSTANCE", instance);
        try {
            int result = command.inheritIO().start().waitFor();
            require(result == 0, "受管操作未完成，请核对签发目录、授权、Python 依赖及节点回执");
        } catch (IOException missing) {
            throw new Problem("无法启动受管工具，请核对 Python 环境。");
        }
    }

    private static final InputStream TERMINAL = new FileInputStream(FileDescriptor.in);

    private static String prompt(String message) throws IOException {
        System.out.print(message + " > ");
        System.out.flush();
        // 不预读后续行，受管操作会将同一终端交给独立签名进程。
        var bytes = new ByteArrayOutputStream();
        for (int c; (c = TERMINAL.read()) != '\n'; ) {
            if (c == -1) throw new EOFException();
            if (c != '\r') bytes.write(c);
            require(bytes.size() < 4096, "输入过长");
        }
        return bytes.toString(StandardCharsets.UTF_8).strip();
    }

    private static Path path(String message) throws IOException {
        var value = prompt(message);
        require(!value.isBlank() && Path.of(value).isAbsolute(), "请填写绝对路径");
        return Path.of(value).normalize();
    }

    private boolean confirm(String action) throws IOException {
        String expected = action + " " + env;
        if (expected.equals(prompt("输入 " + expected + " 确认，其余取消"))) return true;
        System.out.println("已取消。");
        return false;
    }

    private void configure() throws Exception {
        if (System.getenv(HOME) != null) {
            String type = prompt("1 本机偏好  2 站点投递与回执目录  其他返回");
            if ("2".equals(type)) operations("configure");
            if (!"1".equals(type)) return;
        }
        boolean eligible;
        Object id;
        try (var ignored = store.session(true)) {
            var report = inventory();
            id = report.get(INCARNATION);
            eligible = personal(store, DevSettings.parse(config, OS.read(config), env))
                    && "local-verified".equals(map(report.get(H2)).get("signingRoots"));
        }
        System.out.println("本次将替换本机偏好，关闭的功能不会删除已有备份。");
        boolean renew = eligible && "y".equalsIgnoreCase(prompt("仅本人使用的独立 DEV，授权 Setup 使用原根自动续签？[y/N]"));
        boolean configure = "y".equalsIgnoreCase(prompt("配置 age 加密备份？[y/N]"));
        Path directory = configure ? path("仓库外的私有备份目录") : null;
        Path recipient = configure ? path("独立保管的 age 收件人公钥文件") : null;
        String pin = configure ? backup.recipientPin(recipient) : null;
        if (configure) System.out.println("请独立核对 age 公钥 SHA-256 " + pin);
        boolean automatic = configure && "y".equalsIgnoreCase(prompt("Setup 在材料变化时自动备份？[y/N]"));
        if (!confirm("save")) return;
        try (var ignored = store.session(false)) {
            var report = inventory();
            require(id.equals(report.get(INCARNATION)), "配置期间实例已变化");
            if (renew) require(personal(store, DevSettings.parse(config, OS.read(config), env))
                    && "local-verified".equals(map(report.get(H2)).get("signingRoots")), "请重新核对独立 DEV 授权");
            var prefs = new TreeMap<String, Object>();
            prefs.put(ENVIRONMENT, env);
            prefs.put(INCARNATION, id);
            prefs.put(AUTO_RENEW, renew);
            prefs.put(AUTO_BACKUP, automatic);
            if (configure) backup.configure(prefs, directory, recipient, pin);
            OS.atomic(store.base.resolve(SETTINGS), dump(prefs), true);
        }
        System.out.println("已保存。自动化在下次 Setup 生效，首次备份可选择 2。");
    }

    private void local(String action) throws Exception {
        if (RENEW.equals(action)) {
            System.out.println("只为本人独立 DEV 重新签发本地清单。共享环境请联系独立签发方。");
        }
        if (!confirm(action)) return;
        try (var ignored = store.session(false)) {
            if (RENEW.equals(action)) {
                new Preparation(store, env).renew(config);
                renewalNotice();
            }
            var report = inventory();
            var prefs = preferences(store, env, report);
            if (BACKUP.equals(action) || Boolean.TRUE.equals(prefs.get(AUTO_BACKUP)))
                backup.save(config, prefs, false);
        }
    }

    private void restore() throws Exception {
        Path archive = path("选择 .tar.age 备份文件");
        String checksum = prompt("独立保存的密文 SHA-256");
        Path key = path("age 解密身份文件");
        Path output = path("隔离还原目标，必须是新目录");
        if (confirm("restore")) backup.restore(archive, checksum, key, output);
    }

    void run(boolean interactive) throws Exception {
        if (!interactive) {
            status(false);
            return;
        }
        try {
            try { status(false); }
            catch (Problem failure) { System.out.println(failure.getMessage()); }
            while (true) {
                System.out.println("\n1 密钥详情    2 立即备份    3 隔离恢复    4 续签 h2 清单");
                boolean node = System.getenv(NODE) != null;
                System.out.println("5 轮换密钥    6 紧急吊销    7 " + (node ? "签署回执" : "历史与续办")
                        + "  8 自动化设置    0 退出");
                try {
                    switch (prompt("选择操作")) {
                        case "0", "" -> { return; }
                        case "1" -> status(true);
                        case "2" -> local(BACKUP);
                        case "3" -> restore();
                        case "4" -> {
                            if (managed() || !store.dev) operations("manifest");
                            else local(RENEW);
                        }
                        case "5" -> operations("rotate");
                        case "6" -> operations("revoke");
                        case "7" -> operations(node ? "ack" : "history");
                        case "8" -> configure();
                        default -> System.out.println("请选择 0 至 8。");
                    }
                } catch (EOFException closed) {
                    return;
                } catch (Problem problem) {
                    System.out.println("[未完成] " + problem.getMessage());
                } catch (Exception failure) {
                    System.out.println("[未完成] 请核对输入、权限及所需工具。已提交的操作可在历史中核对。");
                }
            }
        } catch (EOFException closed) {
            // 终端关闭不等同于授权。
        }
    }
}
