package com.ingot.env;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.bootstrap.InstallScripts;
import com.ingot.bootstrap.SchemaGate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static com.ingot.env.Formats.require;

/**
 * <p>按权威指纹初装一个空库，或在结构一致时跳过。不删除已有表。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class DatabaseInstaller {
    private static final ObjectMapper JSON = new ObjectMapper();

    private DatabaseInstaller() {
    }

    /**
     * 去掉自增值后的表结构指纹，与交付工具的比对方式一致。
     */
    static String shape(String ddl) {
        try {
            String normalized = ddl.strip().replaceAll("\\bAUTO_INCREMENT=\\d+ ", "");
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * @param platformHash 仅在 IAM 确实要初装时取用，内容是带 {@code {bcrypt}} 前缀的哈希
     * @param clients 仅在 Auth 初装时使用，键为 platform、tenant，值是 client、redirect、scope
     * @return initialize 或 skip
     */
    static String apply(Path repo, String module, String database, String jdbcUrl, String user, String password,
                        Supplier<String> platformHash, Map<String, String[]> clients) throws Exception {
        require(database.matches("[A-Za-z0-9_-]{1,64}"), "数据库名无效");
        Map<String, String> scripts = InstallScripts.load(repo);
        JsonNode sequence = JSON.readTree(scripts.get("databases/init/sequence.json")).get("databases").get(module);
        JsonNode contract = JSON.readTree(Files.readString(repo.resolve("deploy/release/database/" + module + ".json")));
        var expected = new LinkedHashMap<String, String>();
        contract.get("base").fields().forEachRemaining(entry -> expected.put(entry.getKey(), entry.getValue().asText()));
        var migrations = new ArrayList<String>();
        var migrationNodes = contract.get("migrations").fields();
        migrationNodes.forEachRemaining(entry -> {
            migrations.add(entry.getKey());
            entry.getValue().get("after").fields().forEachRemaining(table -> expected.put(table.getKey(), table.getValue().asText()));
        });
        try (Connection connection = DriverManager.getConnection(jdbcUrl, user, password)) {
            connection.setAutoCommit(true);
            boolean exists = exists(connection, database);
            if (exists) connection.setCatalog(database);
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET time_zone = '+00:00'");
            }
            Map<String, String> shapes = exists ? shapes(connection) : Map.of();
            if (SchemaGate.historyOnly(shapes.keySet()) || shapes.containsKey(SchemaGate.HISTORY) && SchemaGate.withoutHistory(shapes).isEmpty())
                throw new Formats.Problem(database + " 已有迁移记录，不能自动初装");
            String decision = SchemaGate.decide(exists, SchemaGate.withoutHistory(shapes), expected);
            if (SchemaGate.SKIP.equals(decision)) return SchemaGate.SKIP;
            if (!SchemaGate.INITIALIZE.equals(decision))
                throw new Formats.Problem(database + " 的结构与权威指纹不一致，已停止且未删除现有表");
            if (!exists) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("CREATE DATABASE `" + database + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
                }
                connection.setCatalog(database);
            }
            if ("iam".equals(module)) set(connection, "ingot_platform_hash", platformHash.get());
            if ("auth".equals(module)) {
                for (String side : List.of("platform", "tenant")) {
                    String[] values = clients.get(side);
                    require(values != null && values.length == 3, "缺少 " + side + " OAuth 客户端");
                    set(connection, "ingot_" + side + "_client", values[0]);
                    set(connection, "ingot_" + side + "_redirect", values[1]);
                    set(connection, "ingot_" + side + "_scope", values[2]);
                }
            }
            for (JsonNode file : sequence) execute(connection, scripts.get(file.asText()));
            for (String name : migrations) {
                Path path = repo.resolve("databases/" + module + "/migrations/" + name);
                require(sha(path).equals(contract.get("migrations").get(name).get("sha256").asText()), "迁移文件摘要不一致 " + name);
                execute(connection, Files.readString(path));
            }
            Map<String, String> actual = SchemaGate.withoutHistory(shapes(connection));
            if (!SchemaGate.SKIP.equals(SchemaGate.decide(true, actual, expected))) {
                var different = expected.keySet().stream().filter(table -> !expected.get(table).equals(actual.get(table))).toList();
                throw new Formats.Problem(database + " 初装后与权威结构不一致: " + different);
            }
            return SchemaGate.INITIALIZE;
        } catch (SQLException e) {
            throw new Formats.Problem(database + " 初始化失败 (" + e.getErrorCode() + ")");
        }
    }

    private static boolean exists(Connection connection, String database) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?")) {
            statement.setString(1, database);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private static Map<String, String> shapes(Connection connection) throws SQLException {
        var names = new ArrayList<String>();
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("SHOW TABLES")) {
            while (rows.next()) names.add(rows.getString(1));
        }
        var shapes = new LinkedHashMap<String, String>();
        for (String name : names) {
            require(name.matches("[A-Za-z0-9_]+"), "库中有无法识别的表");
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SHOW CREATE TABLE `" + name + "`")) {
                require(rows.next(), "无法读取表结构");
                shapes.put(name, shape(rows.getString(2)));
            }
        }
        return shapes;
    }

    private static void set(Connection connection, String name, String value) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SET @" + name + " = ?")) {
            statement.setString(1, value);
            statement.execute();
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
            while (statement.getMoreResults() || statement.getUpdateCount() != -1) {
                // 排空多语句结果，避免连接上留下未读数据。
            }
        }
    }

    private static String sha(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }
}
