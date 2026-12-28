package com.ingot.bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * <p>读取各库空库初装 SQL。发版打包和 DEV 初始化使用同一份文件。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class InstallScripts {
    public static final List<String> DATABASES = List.of("iam", "auth", "member", "security", "file", "audit");

    private InstallScripts() {
    }

    /**
     * 返回该库在初装之后还要执行的增量脚本。没有增量时为空列表。
     */
    public static List<String> migrations(String database) {
        return switch (database) {
            case "auth" -> List.of(
                    "databases/auth/migrations/001_security_ledger.sql",
                    "databases/auth/migrations/002_security_ledger_retention_indexes.sql",
                    "databases/auth/migrations/003_security_outbox_channel.sql",
                    "databases/auth/migrations/004_security_outbox_channel_indexes.sql",
                    "databases/auth/migrations/005_security_retention.sql",
                    "databases/auth/migrations/006_security_recovery.sql");
            case "iam" -> List.of("databases/iam/migrations/039_security_mutation_result.sql");
            case "member", "security", "file", "audit" -> List.of();
            default -> throw new IllegalArgumentException("未知初装库");
        };
    }

    /**
     * <p>已提交的初装文件。包含 {@code databases/init/sequence.json}。</p>
     *
     * @param repo 仓库根目录
     */
    public static Map<String, String> load(Path repo) throws IOException {
        var files = new LinkedHashMap<String, String>();
        for (String database : DATABASES) {
            String name = "databases/init/" + database + ".sql";
            String text = Files.readString(repo.resolve(name));
            verify(database, text);
            files.put(name, text);
        }
        String sequenceName = "databases/init/sequence.json";
        String sequence = Files.readString(repo.resolve(sequenceName));
        for (String database : DATABASES) {
            String name = "databases/init/" + database + ".sql";
            if (!sequence.matches("(?s).*\"" + database + "\"\\s*:\\s*\\[\\s*\"" + Pattern.quote(name) + "\"\\s*].*"))
                throw new IllegalStateException("初装序列与 " + name + " 不一致");
        }
        files.put(sequenceName, sequence);
        return Map.copyOf(files);
    }

    private static void verify(String database, String text) {
        if (text.contains("DROP DATABASE") || text.contains("CREATE DATABASE") || text.contains("\nUSE ") || text.startsWith("USE "))
            throw new IllegalStateException(database + " 初装脚本不能删除、创建或切换数据库");
        switch (database) {
            case "iam" -> {
                if (!text.contains("fw_audit_outbox") || !text.contains("@ingot_platform_hash") || text.contains("{bcrypt}"))
                    throw new IllegalStateException("IAM 初装口令必须使用会话变量");
            }
            case "auth" -> {
                if (!text.contains("oauth2_registered_client") || text.contains("in1088094")
                        || !text.contains("@ingot_platform_client") || !text.contains("@ingot_tenant_redirect")
                        || text.contains("auth_security_control"))
                    throw new IllegalStateException("Auth 初装客户端与权威入口不符");
            }
            case "member" -> {
                if (!text.contains("role_member_user") || text.contains("18612341234"))
                    throw new IllegalStateException("Member 初装包含测试账号");
            }
            case "audit" -> {
                if (!text.contains("CREATE TABLE IF NOT EXISTS audit_event ("))
                    throw new IllegalStateException("Audit 独立库初装缺失");
            }
            case "file" -> {
                if (!text.contains("fw_audit_outbox") || !text.contains("file_upload") || !text.contains("file_reference"))
                    throw new IllegalStateException("File 独立库初装缺失");
            }
            case "security" -> {
                if (!text.contains("INSERT INTO `credential_policy_config`") || text.contains("127.0.0.1"))
                    throw new IllegalStateException("Security 初装种子与正式策略不符");
            }
            default -> throw new IllegalStateException("未知初装库");
        }
    }
}
