package com.ingot.env;

import at.favre.lib.crypto.bcrypt.BCrypt;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.bootstrap.InstallScripts;
import com.ingot.bootstrap.SchemaGate;
import com.ingot.declarations.Workspace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static com.ingot.env.Contract.*;
import static com.ingot.env.Formats.*;
import static com.ingot.env.PrivateFiles.OS;

/**
 * <p>按 env.gradle 的 initialize 分组处理已准备环境。只初装空库，不删除已有数据。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class TargetInit {
    private static final List<String> LEDGER_TABLES = List.of(
            "auth_security_control", "auth_security_binding", "auth_security_context", "auth_security_session",
            "auth_security_token", "auth_security_operation", "auth_security_scope", "auth_security_outbox",
            "auth_security_signing_key");
    private static final String PLACEHOLDER_INCARNATION = "REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION";
    private final Path root;
    private final Path base;
    private final String env;

    TargetInit(Path root, Path base, String env) {
        this.root = root;
        this.base = base;
        this.env = env;
    }

    /**
     * <p>账本维护所需的进程环境。Gradle 在环境锁释放后执行。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    record LedgerJob(Map<String, String> environment, List<String> operations) {
        void finish(Path root) throws Exception {
            LedgerLauncher.maintain(root, environment, operations);
        }
    }

    /**
     * 读取本机配置和已经生成的运行文件，执行所选的数据库和 Nacos 动作，并准备账本维护。
     *
     * @return 需要执行的账本维护；没有或已经是 REQUIRED 时为空
     */
    LedgerJob run(DevSettings.Initialize selected) throws Exception {
        require(selected.present() && selected.selected(), "请在 env.gradle 的 initialize 中选择数据库、Nacos 或账本");
        Map<String, String> common = envFile("common");
        if (!selected.databases().isEmpty()) databases(selected, common);
        if (selected.nacos()) nacos(selected, common);
        LedgerJob job = selected.ledger() ? ledger(common) : null;
        return job;
    }

    /** 只有全选基础库时才自动补齐集中审计库，显式单库操作保持原范围。 */
    static List<String> databaseModules(List<String> selected, String mode) {
        boolean central = AuditEnvironment.services(mode).contains(AUDIT);
        var modules = new LinkedHashSet<>(selected);
        require(central || !modules.contains(AUDIT), "仅 CENTRAL 模式可初始化审计库");
        if (central && InstallScripts.DATABASES.stream().filter(s -> !AUDIT.equals(s)).allMatch(modules::contains))
            modules.add(AUDIT);
        return List.copyOf(modules);
    }

    private void databases(DevSettings.Initialize selected, Map<String, String> common) throws Exception {
        boolean adminUser = !selected.adminUsername().isBlank();
        boolean adminPassword = !selected.adminPassword().isBlank();
        require(adminUser == adminPassword, "initialize 的管理账号和密码必须同时填写");
        Map<String, String[]> clients = Map.of();
        String mode = common.getOrDefault(Workspace.AUDIT_MODE, Workspace.DEFAULT_AUDIT_MODE);
        var modules = databaseModules(selected.databases(), mode);
        require(!modules.contains(AUDIT) || Files.isRegularFile(base.resolve(Outputs.runtimePath(AUDIT))),
                "缺少集中审计运行配置，请重新执行 Setup 和 Check");
        for (String module : modules) {
            Map<String, String> service = merged(module, common);
            String database = databaseName(module, service);
            String url = jdbcUrl(service, "", DEV.equals(env));
            // 新库的管理连接复用现有初始化入口，运行配置只包含独立账号。
            var admin = AUDIT.equals(module) ? merged(IAM, common) : service;
            String user = credential(selected.adminUsername(), admin.get("MYSQL_USERNAME"), "MySQL 账号");
            String password = credential(selected.adminPassword(), admin.get("MYSQL_PASSWORD"), "MySQL 密码");
            if (AUTH.equals(module) && clients.isEmpty()) clients = clients();
            Map<String, String[]> oauth = clients;
            String result = DatabaseInstaller.apply(root, module, database, url, user, password, () -> platformHash(selected), oauth);
            if (AUDIT.equals(module)) {
                boolean managed = Boolean.TRUE.equals(json(OS.read(base.resolve(Store.MATERIAL))).get("managedAuditUser"));
                auditAccount(service, database, url, user, password, managed);
            }
            System.out.println(database + (SchemaGate.INITIALIZE.equals(result) ? " 已初装" : " 结构已一致，跳过"));
        }
    }

    private void nacos(DevSettings.Initialize selected, Map<String, String> common) throws Exception {
        String address = common.get("NACOS_SERVER_ADDR");
        require(address != null && !address.isBlank(), "缺少 NACOS_SERVER_ADDR，请先运行 Setup");
        var publisher = new NacosPublisher(address, common.getOrDefault(NAMESPACE, "ingot"), group(env),
                common.get("NACOS_USERNAME"), common.get("NACOS_PASSWORD"));
        int[] counts = publisher.publish(snapshot(), names(root, group(env)), selected.overwrite());
        System.out.println("Nacos 已发布 " + counts[0] + " 项，跳过 " + counts[1] + " 项");
    }

    private LedgerJob ledger(Map<String, String> common) throws Exception {
        Map<String, String> auth = merged(AUTH, common);
        String database = databaseName(AUTH, auth);
        String user = credential("", auth.get("MYSQL_USERNAME"), "MySQL 账号");
        String password = credential("", auth.get("MYSQL_PASSWORD"), "MySQL 密码");
        String url = jdbcUrl(auth, database, DEV.equals(env));
        List<String> operations = ledgerOperations(url, user, password);
        if (operations.isEmpty()) {
            System.out.println("账本已是 REQUIRED，跳过");
            return null;
        }
        Map<String, Object> authDoc = yaml(file(snapshot().resolve(AUTH_FILE)), AUTH_FILE);
        Map<String, Object> ledger = map(map(map(authDoc.get("ingot")).get("security")).get("ledger"));
        String incarnation = String.valueOf(ledger.get(INCARNATION));
        require(!PLACEHOLDER_INCARNATION.equals(incarnation) && incarnation.matches("[A-Za-z0-9_-]{16,64}"),
                "账本实例仍未生成，请先运行 Setup");
        Map<String, Object> material = json(OS.read(base.resolve(com.ingot.env.Store.MATERIAL)));
        require(incarnation.equals(material.get(INCARNATION)), "账本实例与密钥材料不一致");
        Map<String, String> stored = strings(material.get(com.ingot.env.Materials.KEYS));
        String current = String.valueOf(ledger.get("current-key-id"));
        Map<String, String> ring = keys(map(ledger.get(RING)), auth, stored);
        require(ring.containsKey(current), "current-key-id 不在密钥环中");
        var environment = new TreeMap<String, String>();
        environment.put("LEDGER_STORAGE_MODE", storageMode(authDoc, auth));
        environment.put("LEDGER_JDBC_URL", url);
        environment.put("LEDGER_JDBC_USER", user);
        environment.put("LEDGER_JDBC_PASSWORD", password);
        environment.put("LEDGER_INCARNATION", incarnation);
        environment.put("LEDGER_CURRENT_KEY_ID", current);
        environment.put("LEDGER_ENCRYPTION_KEYS", new ObjectMapper().writeValueAsString(ring));
        environment.put("LEDGER_INDEX_KEY", secret(String.valueOf(ledger.get("index-key")), auth, stored));
        return new LedgerJob(environment, operations);
    }

    private List<String> ledgerOperations(String url, String user, String password) throws Exception {
        try (Connection connection = DriverManager.getConnection(url, user, password)) {
            if (!table(connection, LEDGER_TABLES.getFirst()))
                throw new Problem("Auth 账本表不存在。请把 auth 加入 initialize.databases 后重试");
            long rows = 0;
            long control = count(connection, LEDGER_TABLES.getFirst());
            for (String table : LEDGER_TABLES) rows += count(connection, table);
            if (rows == 0) return List.of("initialize", "promote");
            String mode = scalar(connection, "SELECT mode FROM auth_security_control");
            if (control == 1 && "PREPARE".equals(mode) && rows == 1) return List.of("promote");
            if (control == 1 && "REQUIRED".equals(mode)) return List.of();
            throw new Problem("账本已有无法自动接管的数据，已停止");
        } catch (java.sql.SQLException e) {
            throw new Problem("账本状态读取失败 (" + e.getErrorCode() + ")");
        }
    }

    private static boolean table(Connection connection, String name) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?")) {
            statement.setString(1, name);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() && rows.getInt(1) == 1;
            }
        }
    }

    private static long count(Connection connection, String table) throws Exception {
        try (ResultSet rows = connection.createStatement().executeQuery("SELECT COUNT(*) FROM `" + table + "`")) {
            require(rows.next(), "无法读取账本行数");
            return rows.getLong(1);
        }
    }

    private static String scalar(Connection connection, String sql) throws Exception {
        try (ResultSet rows = connection.createStatement().executeQuery(sql)) {
            return rows.next() ? rows.getString(1) : "";
        }
    }

    private String storageMode(Map<String, Object> authDoc, Map<String, String> auth) throws Exception {
        Object mode = map(map(map(authDoc.get("ingot")).get("security")).get("ledger")).get("storage-mode");
        if (mode == null) {
            Map<String, Object> database = yaml(file(snapshot().resolve("in-database.yml")), "in-database.yml");
            mode = map(map(map(database.get("ingot")).get("security")).get("ledger")).get("storage-mode");
        }
        String value = auth.getOrDefault(MODE, String.valueOf(mode));
        require(value.equals("standalone") || value.equals("group-replication"), "请核对 storage-mode");
        return value;
    }

    private Map<String, String> keys(Map<String, Object> ring, Map<String, String> auth, Map<String, String> stored) {
        var keys = new TreeMap<String, String>();
        ring.forEach((version, reference) -> keys.put(version, secret(String.valueOf(reference), auth, stored)));
        return keys;
    }

    private static String secret(String reference, Map<String, String> auth, Map<String, String> stored) {
        require(reference.startsWith("${") && reference.endsWith("}"), "账本密钥引用无效");
        String name = reference.substring(2, reference.length() - 1);
        String value = auth.get(name);
        require(value != null && !value.isBlank() && value.equals(stored.get(name)), "运行文件与密钥材料不一致");
        return value;
    }

    private String platformHash(DevSettings.Initialize selected) {
        String password = selected.platformPassword();
        if (password.isBlank()) {
            require(DEV.equals(env), "TEST 和 PROD 必须填写 initialize.platformPassword");
            password = "11111111";
        }
        return "{bcrypt}" + BCrypt.withDefaults().hashToString(10, password.toCharArray());
    }

    private Map<String, String[]> clients() throws Exception {
        Map<String, Object> document = yaml(file(snapshot().resolve("in-bff-apps.yml")), "in-bff-apps.yml");
        var apps = (List<?>) map(map(document.get("ingot")).get("bff")).get("apps");
        var result = new LinkedHashMap<String, String[]>();
        for (Object item : apps) {
            Map<String, Object> app = map(item);
            String side = String.valueOf(app.get("domain")).toLowerCase(java.util.Locale.ROOT);
            if (!side.equals("platform") && !side.equals("tenant")) continue;
            result.put(side, new String[]{String.valueOf(app.get("oauth-client-id")),
                    String.valueOf(app.get("oauth-redirect-uri")), String.valueOf(app.get("oauth-scope"))});
        }
        require(result.keySet().equals(java.util.Set.of("platform", "tenant")), "快照缺少平台和租户 OAuth 客户端");
        return result;
    }

    private Map<String, String> merged(String module, Map<String, String> common) throws Exception {
        var values = new TreeMap<>(common);
        String own = OS.read(base.resolve(Environment.RUNTIME).resolve(module + ".env"));
        if (own != null) values.putAll(parse(own, module + ".env"));
        return values;
    }

    private Map<String, String> envFile(String name) throws Exception {
        String text = OS.read(base.resolve(Environment.RUNTIME).resolve(name + ".env"));
        require(text != null, "缺少运行文件。请先运行 Setup");
        return parse(text, name + ".env");
    }

    /** 只为本实例新生成的随机账号授权。已有账号仅验证连接，不重置密码或扩权。 */
    private void auditAccount(Map<String, String> service, String database, String url,
                              String admin, String secret, boolean managed) throws SQLException {
        String user = service.get(AuditEnvironment.USER);
        String password = service.get(AuditEnvironment.PASSWORD);
        String target = jdbcUrl(service, database, DEV.equals(env));
        try {
            verifyAuditAccount(target, user, password);
            return;
        } catch (SQLException failure) {
            if (!managed || failure.getErrorCode() != 1045 && failure.getErrorCode() != 1130) throw failure;
        }
        require(user.matches("ingot_audit_[a-f0-9]{16}"), "自动创建的审计账号名称不符");
        String account = "'" + user + "'@'%'";
        try (var connection = DriverManager.getConnection(url, admin, secret);
             var create = connection.prepareStatement("CREATE USER " + account + " IDENTIFIED BY ?");
             var grant = connection.createStatement()) {
            create.setString(1, password);
            create.execute();
            grant.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON `" + database + "`.audit_event TO " + account);
        }
        verifyAuditAccount(target, user, password);
    }

    private static void verifyAuditAccount(String target, String user, String password) throws SQLException {
        try (var connection = DriverManager.getConnection(target, user, password);
             var statement = connection.createStatement()) {
            statement.execute("SELECT event_id FROM audit_event WHERE 1=0");
        }
    }

    private static String databaseName(String module, Map<String, String> env) {
        String name = switch (module) {
            case IAM -> env.get(DATABASE);
            case AUDIT -> env.getOrDefault(AuditEnvironment.DATABASE, "ingot_audit");
            default -> env.getOrDefault(MYSQL_DATABASE, "ingot_" + module);
        };
        require(name != null && name.matches("[A-Za-z0-9_-]{1,64}"), module + " 数据库名无效");
        return name;
    }

    private static String credential(String override, String fallback, String label) {
        String value = override == null || override.isBlank() ? fallback : override;
        require(value != null && !value.isBlank(), "缺少" + label + "。请先在 env.gradle 填写并重新 Setup");
        return value;
    }

    static String jdbcUrl(Map<String, String> service, String database, boolean dev) {
        String host = service.getOrDefault("MYSQL_HOST", dev ? "localhost" : "mysql-db");
        require(host.matches("[A-Za-z0-9._-]{1,253}"), "MySQL 地址无效");
        int port = port(service.getOrDefault("MYSQL_PORT", "3306"));
        String ssl = service.getOrDefault("MYSQL_SSL", "false");
        require(ssl.equalsIgnoreCase("true") || ssl.equalsIgnoreCase("false"), "MYSQL_SSL 无效");
        String options = database.isEmpty() ? "allowMultiQueries=true&" : "";
        return "jdbc:mysql://" + host + ":" + port + "/" + database + "?" + options
                + "characterEncoding=UTF-8&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
                + "&allowPublicKeyRetrieval=true&useSSL=" + ssl;
    }

    private static int port(String value) {
        int port;
        try {
            port = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new Problem("MySQL 端口无效");
        }
        require(port > 0 && port <= 65535, "MySQL 端口无效");
        return port;
    }

    private Path snapshot() {
        return base.resolve("nacos").resolve(group(env));
    }
}
