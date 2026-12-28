import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

/**
 * <p>用服务制品中的 Spring Boot 加载隔离快照，核对进程环境在属性绑定后的实际取值。</p>
 * <p>按制品声明的顺序在本地装入各 Data ID，不启动应用或连接中间件。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class SpringConfigCheck {
    private final StandardEnvironment environment = new StandardEnvironment();

    private SpringConfigCheck() {
    }

    /**
     * 检查一个服务和环境组合。诊断只显示属性名称。
     *
     * @param args 制品资源目录、快照目录、服务名和 profile
     */
    public static void main(String[] args) {
        try {
            new SpringConfigCheck().check(Path.of(args[0]), Path.of(args[1]), args[2], args[3]);
        } catch (Exception failure) {
            throw new IllegalStateException("Spring configuration check failed: " + failure.getClass().getSimpleName());
        }
    }

    private void load(Path path) throws Exception {
        var loader = new YamlPropertySourceLoader();
        for (var source : loader.load(path.getFileName().toString(), new FileSystemResource(path))) {
            environment.getPropertySources().addLast(source);
        }
    }

    private void check(Path resources, Path snapshot, String service, String profile) throws Exception {
        load(resources.resolve("application-" + profile + ".yml"));
        load(resources.resolve("application.yml"));
        List<String> imports = new ArrayList<>();
        for (int index = 0; ; index++) {
            String item = environment.getProperty("spring.config.import[" + index + "]");
            if (item == null) {
                break;
            }
            imports.add(item.substring(item.lastIndexOf(':') + 1));
        }
        Collections.reverse(imports);
        for (String name : imports) {
            load(snapshot.resolve(name));
        }
        expect("spring.application.name", "in-service-" + service);
        expect("spring.cloud.nacos.config.group", snapshot.getFileName().toString());
        expect("spring.cloud.nacos.discovery.group", snapshot.getFileName().toString());
        fromProcess("spring.cloud.nacos.password", "NACOS_PASSWORD");
        fromProcess("spring.data.redis.password", "REDIS_PASSWORD");
        fromProcess("ingot.audit.mode", "AUDIT_MODE");
        if (service.equals("audit")) {
            fromProcess("spring.datasource.username", "AUDIT_DATABASE_USER");
            fromProcess("spring.datasource.password", "AUDIT_DATABASE_PASSWORD");
            if (!value("spring.datasource.url").contains("/" + System.getenv().getOrDefault("AUDIT_DATABASE", "ingot_audit") + "?")) {
                throw new AssertionError("audit database");
            }
            return;
        }
        if (!Set.of("gateway", "bff").contains(service)) {
            fromProcess("spring.datasource.username", "MYSQL_USERNAME");
            fromProcess("spring.datasource.password", "MYSQL_PASSWORD");
        }
        if (service.equals("iam") && !value("spring.datasource.url").contains("/" + System.getenv("IAM_DATABASE") + "?")) {
            throw new AssertionError("spring.datasource.url");
        }
        if (service.equals("file")) {
            fromProcess("ingot.file.endpoint", "MINIO_URL");
            fromProcess("ingot.file.access-key", "MINIO_ACCESS_KEY");
            fromProcess("ingot.file.secret-key", "MINIO_SECRET_KEY");
        } else if (System.getenv("MINIO_SECRET_KEY") != null || System.getenv("MINIO_ACCESS_KEY") != null) {
            throw new AssertionError("unexpected storage credentials for " + service);
        }
        if (Set.of("iam", "auth").contains(service)) {
            fromProcess("ingot.security.ledger.storage-mode", "INGOT_SECURITY_LEDGER_STORAGE_MODE");
        }
        String authority = "ingot.security.session-authority.";
        if (service.equals("auth")) {
            for (String caller : List.of("bff", "gateway", "iam", "member", "security", "file")) {
                fromProcess(authority + "callers." + caller + ".secret", caller.toUpperCase(Locale.ROOT) + "_AUTHORITY_HMAC_KEY");
            }
            fromProcess("ingot.security.ledger.index-key", "AUTH_LEDGER_INDEX_KEY");
            expect("ingot.security.retention.outbox-batches", "1");
        } else {
            expect(authority + "client-id", service);
            fromProcess(authority + "client-secret", service.toUpperCase(Locale.ROOT) + "_AUTHORITY_HMAC_KEY");
        }
    }

    private String value(String name) {
        return Binder.get(environment).bind(name, String.class).orElseThrow(() -> new AssertionError(name));
    }

    private void fromProcess(String name, String variable) {
        expect(name, System.getenv(variable));
    }

    private void expect(String name, String expected) {
        if (!value(name).equals(expected)) {
            throw new AssertionError(name);
        }
    }
}
