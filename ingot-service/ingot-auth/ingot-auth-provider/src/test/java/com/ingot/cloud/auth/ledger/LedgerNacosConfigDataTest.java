package com.ingot.cloud.auth.ledger;

import java.util.stream.Stream;
import com.ingot.framework.commons.model.security.LedgerStorageMode;
import com.ingot.framework.security.oauth2.server.authorization.SecurityLedgerStorageConfiguration;
import com.ingot.framework.security.oauth2.server.authorization.SecurityLedgerStorageProperties;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>从本轮独立临时Nacos组实际导入拓扑，不启用数据库自动装配、迁移或初始化。</p>
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named = "NACOS_STORAGE_TEST_GROUP_PREFIX", matches = "CODEX_STORAGE_.+")
class LedgerNacosConfigDataTest {
    static Stream<Arguments> modes() {
        return Stream.of("dev", "test", "prod").flatMap(profile -> Stream.of(LedgerStorageMode.values())
                .map(mode -> Arguments.of(profile, mode)));
    }
    @ParameterizedTest @MethodSource("modes")
    void actualConfigDataImportBindsModeInEveryProfile(String profile, LedgerStorageMode mode) {
        String group = System.getenv("NACOS_STORAGE_TEST_GROUP_PREFIX") + "_" + profile + "_" + mode.name();
        try (var context = new SpringApplicationBuilder(ProbeConfiguration.class).web(WebApplicationType.NONE).run(
                "--spring.config.name=storage-mode-probe", "--spring.application.name=storage-mode-probe",
                "--spring.profiles.active=" + profile, "--spring.config.import=nacos:in-database.yml?refreshEnabled=false",
                "--spring.cloud.nacos.server-addr=${NACOS_STORAGE_TEST_SERVER_ADDR}",
                "--spring.cloud.nacos.username=${NACOS_STORAGE_TEST_USER}",
                "--spring.cloud.nacos.password=${NACOS_STORAGE_TEST_PASSWORD}",
                "--spring.cloud.nacos.config.namespace=${NACOS_STORAGE_TEST_NAMESPACE}",
                "--spring.cloud.nacos.config.group=" + group,
                "--spring.cloud.nacos.discovery.enabled=false", "--spring.main.banner-mode=off",
                "--logging.config=classpath:logback-storage-probe.xml",
                "--logging.level.root=WARN", "--logging.level.com.alibaba.nacos=ERROR")) {
            assertSame(mode, context.getBean(SecurityLedgerStorageProperties.class).requiredMode());
            assertEquals(0, context.getBeanNamesForType(javax.sql.DataSource.class).length);
            assertEquals(0, context.getBeanNamesForType(JdbcSecurityLedger.class).length);
        }
    }

    /**
     * <p>只注册模式消费，无数据源、定时任务、HTTP或账本服务。</p>
     * @author jy
     * @since 1.0.0
     */
    @Configuration(proxyBeanMethods = false)
    @Import(SecurityLedgerStorageConfiguration.class)
    static class ProbeConfiguration { }
}
