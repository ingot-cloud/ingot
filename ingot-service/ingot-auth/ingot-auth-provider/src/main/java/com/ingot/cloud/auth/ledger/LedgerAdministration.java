package com.ingot.cloud.auth.ledger;

import com.ingot.framework.commons.utils.SecretPolicy;
import java.util.Map;
import com.ingot.framework.commons.model.security.LedgerStorageMode;
import com.ingot.framework.security.oauth2.server.authorization.SecurityLedgerStorageProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * <p>离线维护入口；只从外部环境读取秘密，不启动HTTP，也不从Redis收编身份。</p>
 * @author jy
 * @since 1.0.0
 */
public final class LedgerAdministration {
    private static final String INITIALIZE = "initialize";
    private static final String PROMOTE = "promote";
    private static final String RESTORE_PREPARE = "restore-prepare";
    private static final String ALLOW_SWITCH = "allow-switch";
    private static final String STOP_SWITCH = "stop-switch";
    private static final String ROTATE = "jwt-rotate";
    private static final String REVOKE = "jwt-revoke";
    private static final String REWRAP = "rewrap";
    private static final String REFERENCES = "references";
    private LedgerAdministration() { }

    /** 迁移DDL之后显式初始化/提升门禁；灾备前必须停止并隔离旧应用。 */
    public static void main(String[] arguments) {
        try {
            if (arguments.length != 1) throw new IllegalArgumentException("One maintenance operation is required");
            var environment = System.getenv();
            LedgerStorageMode mode = storageMode(environment);
            String url = required(environment, "LEDGER_JDBC_URL");
            if (!url.contains("connectionTimeZone=UTC") || !url.contains("forceConnectionTimeZoneToSession=true"))
                throw new IllegalArgumentException("Explicit UTC JDBC configuration is required");
            var source = new DriverManagerDataSource(url, required(environment, "LEDGER_JDBC_USER"), required(environment, "LEDGER_JDBC_PASSWORD"));
            var jdbc = new JdbcTemplate(source);
            Map<String, String> keys = new ObjectMapper().readValue(required(environment, "LEDGER_ENCRYPTION_KEYS"), new TypeReference<>() { });
            var crypto = new LedgerCryptography(required(environment, "LEDGER_CURRENT_KEY_ID"), keys, required(environment, "LEDGER_INDEX_KEY"),
                    REWRAP.equals(arguments[0]));
            var ledger = new JdbcSecurityLedger(jdbc, new DataSourceTransactionManager(source), new LedgerStorageGuard(jdbc, mode), crypto, required(environment, "LEDGER_INCARNATION"));
            switch (arguments[0]) {
                case REFERENCES -> {
                    for (var table : LedgerTable.values()) System.out.println(table.getValue() + " " + ledger.references(table));
                }
                case REWRAP -> System.out.println(ledger.rewrap(LedgerTable.getEnum(required(environment, "LEDGER_TABLE")),
                        Integer.parseInt(required(environment, "LEDGER_BATCH")), SecretPolicy.batchLimit(),
                        Integer.parseInt(environment.getOrDefault("LEDGER_SKIPPED", "0"))));
                case ROTATE, REVOKE -> {
                    if (!SecretPolicy.managed()) throw new IllegalStateException("Signed policy required");
                    var signing = new LedgerSigningKeys(ledger, java.time.Duration.parse(required(environment, "LEDGER_JWT_LIFETIME")),
                            java.time.Duration.parse(required(environment, "LEDGER_JWT_GRACE")));
                    String id = required(environment, "LEDGER_JWT_KID");
                    if (ROTATE.equals(arguments[0])) signing.rotate(id, SecretPolicy.active(SecretPolicy.JWT, null));
                    else signing.revoke(id);
                }
                case INITIALIZE -> ledger.initializeEmpty();
                case PROMOTE -> ledger.promotePrepared();
                case RESTORE_PREPARE -> {
                    SecretPolicy.requireRecovery(environment.get("LEDGER_OPERATION_ID"), required(environment, "LEDGER_INCARNATION"));
                    ledger.prepareRestoredIncarnation(required(environment, "LEDGER_RESTORED_INCARNATION"));
                }
                case ALLOW_SWITCH -> ledger.allowOrganizationSwitch(true);
                case STOP_SWITCH -> ledger.allowOrganizationSwitch(false);
                default -> throw new IllegalArgumentException("Unknown ledger maintenance operation");
            }
            System.out.println("Ledger maintenance completed: " + arguments[0]);
        } catch (Exception exception) {
            // JDBC异常可能带连接或参数；禁止把底层异常打印到维护日志。
            System.err.println("Ledger maintenance failed; authority remains unavailable. Check storage mode, durability and configuration.");
            System.exit(1);
        }
    }
    static LedgerStorageMode storageMode(Map<String, String> environment) {
        return LedgerStorageMode.getEnum(required(environment, SecurityLedgerStorageProperties.STORAGE_MODE_ENV));
    }

    private static String required(Map<String, String> environment, String name) {
        String value = environment.get(name); if (value == null || value.isBlank()) throw new IllegalArgumentException("Required ledger configuration missing"); return value;
    }
}
