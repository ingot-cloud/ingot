package com.ingot.framework.security.oauth2.server.authorization;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import com.ingot.framework.commons.model.security.LedgerStorageMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.FileSystemResource;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * <p>验证真实Spring绑定、全profile模式矩阵和仓库Nacos导入后的字段覆盖。</p>
 * @author jy
 * @since 1.0.0
 */
class SecurityLedgerStorageConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(SecurityLedgerStorageConfiguration.class);

    static Stream<Arguments> allowedModes() {
        return Stream.of("dev", "test", "prod").flatMap(profile -> Stream.of(LedgerStorageMode.values())
                .map(mode -> Arguments.of(profile, mode)));
    }
    static Stream<Arguments> rejectedModes() {
        return Stream.of("dev", "test", "prod").flatMap(profile -> Stream.of("", "auto", "GR", "STANDALONE", "group_replication")
                .map(value -> Arguments.of(profile, value)));
    }
    @ParameterizedTest @MethodSource("allowedModes")
    void everyProfileAcceptsBothExplicitModes(String profile, LedgerStorageMode mode) {
        runner.withPropertyValues("spring.profiles.active=" + profile,
                SecurityLedgerStorageProperties.STORAGE_MODE_PROPERTY + "=" + mode.getValue()).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(SecurityLedgerStorageProperties.class).requiredMode()).isSameAs(mode);
        });
    }
    @ParameterizedTest @MethodSource("rejectedModes")
    void invalidAndBlankModesFailBinding(String profile, String value) {
        runner.withPropertyValues("spring.profiles.active=" + profile,
                SecurityLedgerStorageProperties.STORAGE_MODE_PROPERTY + "=" + value)
                .run(context -> assertThat(context).hasFailed());
    }
    @Test void missingModeHasNoImplicitDefault() {
        runner.run(context -> assertThat(context).hasFailed());
    }
    @Test void nacosDatabaseFilesBindAndServiceOverrideDoesNotEraseAuthSettings() throws Exception {
        Path root = Path.of("").toAbsolutePath();
        while (!Files.exists(root.resolve("settings.gradle"))) root = root.getParent();
        for (String group : new String[]{"DEV_GROUP", "TEST_GROUP", "PROD_GROUP"}) {
            var sources = new YamlPropertySourceLoader().load(group,
                    new FileSystemResource(root.resolve("nacos").resolve(group).resolve("in-database.yml")));
            var actual = runner.withInitializer(context -> sources.forEach(context.getEnvironment().getPropertySources()::addLast));
            actual.run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBean(SecurityLedgerStorageProperties.class).requiredMode()).isSameAs(
                        group.equals("DEV_GROUP") ? LedgerStorageMode.STANDALONE : LedgerStorageMode.GROUP_REPLICATION);
            });
            actual.withPropertyValues(SecurityLedgerStorageProperties.STORAGE_MODE_PROPERTY + "=" + LedgerStorageMode.VALUE_STANDALONE,
                    "ingot.security.ledger.incarnation=fixture-incarnation").run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBean(SecurityLedgerStorageProperties.class).requiredMode()).isSameAs(LedgerStorageMode.STANDALONE);
                assertThat(context.getEnvironment().getProperty("ingot.security.ledger.incarnation")).isEqualTo("fixture-incarnation");
            });
        }
    }
}
