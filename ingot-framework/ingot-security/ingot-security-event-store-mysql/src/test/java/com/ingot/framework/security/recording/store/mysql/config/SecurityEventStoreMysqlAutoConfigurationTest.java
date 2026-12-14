package com.ingot.framework.security.recording.store.mysql.config;

import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.ingot.framework.security.recording.config.SecurityEventProperties;
import com.ingot.framework.security.recording.config.SecurityEventRecordingAutoConfiguration;
import com.ingot.framework.security.recording.spool.FileSpoolAutoConfiguration;
import com.ingot.framework.security.recording.spi.SecurityEventRetentionHandler;
import com.ingot.framework.security.recording.spi.SecurityEventStore;
import com.ingot.framework.security.recording.store.mysql.MySqlSecurityEventRetentionHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.lang.reflect.Method;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import com.ingot.framework.security.event.codes.SecurityEventCategoryCodes;
import com.ingot.framework.security.event.codes.SecurityEventCodes;
import com.ingot.framework.security.recording.model.CursorPageRequest;
import com.ingot.framework.security.recording.model.SecurityEventQuery;
import com.ingot.framework.security.recording.spi.SecurityEventQueryRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import javax.sql.DataSource;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <p>验证 MySQL Store 自动配置能在 recording 之前注册 {@link SecurityEventStore}。</p>
 */
class SecurityEventStoreMysqlAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DataSourceAutoConfiguration.class,
                    DataSourceTransactionManagerAutoConfiguration.class,
                    TransactionAutoConfiguration.class,
                    JacksonAutoConfiguration.class,
                    MybatisPlusAutoConfiguration.class,
                    SecurityEventStoreMysqlMapperAutoConfiguration.class,
                    SecurityEventStoreMysqlAutoConfiguration.class,
                    FileSpoolAutoConfiguration.class,
                    SecurityEventRecordingAutoConfiguration.class))
            .withPropertyValues(
                    "spring.datasource.url=jdbc:h2:mem:security-event-store;MODE=MySQL;DB_CLOSE_DELAY=-1",
                    "spring.datasource.driver-class-name=org.h2.Driver",
                    "spring.datasource.username=sa",
                    "spring.datasource.password=",
                    "mybatis-plus.mapper-locations=classpath*:/mapper/*Mapper.xml",
                    "ingot.security.event.enabled=true",
                    "ingot.security.event.target=local",
                    "ingot.security.event.primary-store=mysql",
                    "ingot.security.event.delivery.spool.enabled=false");

    @Test
    void cursorKeepsExtensionAndIsolatesGatewayEventsAtSameSecond(@TempDir Path spoolDir) {
        contextRunner.withPropertyValues("ingot.security.event.delivery.spool.directory=" + spoolDir).run(context -> {
            var jdbc = new JdbcTemplate(context.getBean(DataSource.class));
            jdbc.execute("CREATE TABLE fw_security_event (id BIGINT PRIMARY KEY, event_id VARCHAR(32), "
                    + "received_at TIMESTAMP, event_category VARCHAR(40), event_type VARCHAR(40), "
                    + "source_module VARCHAR(40), extension VARCHAR(256))");
            var time = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            String type = SecurityEventCodes.HONEYPOT_HIT;
            String category = SecurityEventCategoryCodes.ACCESS;
            for (long i = 1; i <= 6; i++) {
                jdbc.update("INSERT INTO fw_security_event VALUES(?,?,?,?,?,?,?)", i, String.valueOf(i),
                        java.time.LocalDateTime.ofInstant(i == 6 ? time.minusSeconds(600) : time, java.time.ZoneOffset.UTC),
                        i == 5 ? SecurityEventCategoryCodes.AUTH : category,
                        i == 4 ? SecurityEventCodes.BLACKLIST_BLOCK : type, i == 3 ? "AUTH" : "GATEWAY",
                        "{\"method\":\"POST\"}");
            }
            var query = new SecurityEventQuery(time.minusSeconds(60), time, type, category,
                    null, null, "GATEWAY", null);
            var repo = context.getBean(SecurityEventQueryRepository.class);
            var page = repo.query(query, CursorPageRequest.firstPage(1));
            assertThat(page.hasMore()).isTrue();
            assertThat(page.items().getFirst().getEventId()).isEqualTo("2");
            assertThat(page.items().getFirst().getExtension()).isEqualTo(Map.of("method", "POST"));
            var last = repo.query(query, new CursorPageRequest(1, page.nextCursorReceivedAt(), page.nextCursorId()));
            assertThat(last.hasMore()).isFalse();
            assertThat(last.items().getFirst().getEventId()).isEqualTo("1");
            jdbc.execute("DROP TABLE fw_security_event");
        });
    }

    @Test
    @DisplayName("target=local 时注册 SecurityEventStore 与 dispatcher")
    void registersSecurityEventStoreBeforeDispatcher(@TempDir Path spoolDir) {
        contextRunner.withPropertyValues("ingot.security.event.delivery.spool.directory=" + spoolDir).run(context -> {
            assertThat(context).hasSingleBean(SecurityEventStore.class);
            assertThat(context.getBean(SecurityEventStore.class).storeId()).isEqualTo("mysql");
            assertThat(context).hasSingleBean(SecurityEventProperties.class);
            assertThat(context).hasBean("securityEventRecordingDispatcher");
        });
    }

    @Test
    @DisplayName("同时存在 memory/durable RecordQueue 时 retention 让步探测不抛多 Bean 异常")
    void retentionYieldDoesNotFailOnMultipleRecordQueues(@TempDir Path spoolDir) {
        contextRunner
                .withPropertyValues(
                        "ingot.security.event.delivery.spool.enabled=true",
                        "ingot.security.event.delivery.spool.directory=" + spoolDir,
                        "ingot.security.event.retention.enabled=true",
                        "ingot.security.event.retention.days=30")
                .run(context -> {
                    assertThat(context).hasBean("memoryRecordQueue");
                    assertThat(context).hasBean("durableRecordQueue");
                    SecurityEventRetentionHandler handler = context.getBean(SecurityEventRetentionHandler.class);
                    assertThat(handler).isInstanceOf(MySqlSecurityEventRetentionHandler.class);
                    try {
                        Method shouldYield = MySqlSecurityEventRetentionHandler.class
                                .getDeclaredMethod("shouldYield");
                        shouldYield.setAccessible(true);
                        assertThat(shouldYield.invoke(handler)).isEqualTo(false);
                    } catch (ReflectiveOperationException e) {
                        throw new AssertionError("shouldYield must resolve unique queue beans", e);
                    }
                });
    }
}
