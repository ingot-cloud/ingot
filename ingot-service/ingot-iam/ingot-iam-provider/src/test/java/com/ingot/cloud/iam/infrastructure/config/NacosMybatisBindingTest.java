package com.ingot.cloud.iam.infrastructure.config;

import java.io.IOException;
import java.nio.file.Path;
import javax.sql.DataSource;

import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.baomidou.mybatisplus.autoconfigure.MybatisPlusProperties;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <p>核对三组配置的应用、依赖和 SDK 映射只加载一次，并验证 SqlSessionFactory 的有效默认值。</p>
 * @author jy
 * @since 1.0.0
 */
class NacosMybatisBindingTest {
    @ParameterizedTest
    @ValueSource(strings = {"DEV_GROUP", "TEST_GROUP", "PROD_GROUP"})
    void activePlusConfigurationPreservesEffectiveDefaults(String group) {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(MybatisPlusAutoConfiguration.class))
                .withBean(DataSource.class, () -> new DriverManagerDataSource("jdbc:h2:mem:nacos-binding", "sa", ""))
                .withInitializer(application -> {
                    Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
                    while (!root.resolve("settings.gradle").toFile().exists()) root = root.getParent();
                    try {
                        new YamlPropertySourceLoader().load("repository-database-nacos",
                                        new FileSystemResource(root.resolve("nacos").resolve(group).resolve("in-database.yml")))
                                .forEach(source -> application.getEnvironment().getPropertySources().addLast(source));
                    } catch (IOException failure) { throw new IllegalStateException(failure); }
                })
                .run(application -> {
                    assertThat(application).hasNotFailed().hasSingleBean(SqlSessionFactory.class);
                    var locations = application.getBean(MybatisPlusProperties.class).resolveMapperLocations();
                    assertThat(locations).extracting(Resource::getFilename)
                            .containsOnlyOnce("IamIdentityMapper.xml", "SecurityEventStoreMapper.xml",
                                    "AccountLockStateMapper.xml");
                    var configuration = application.getBean(SqlSessionFactory.class).getConfiguration();
                    assertThat(configuration.hasResultMap(
                            "com.ingot.cloud.iam.infrastructure.persistence.mapper.IamIdentityMapper.identity")).isTrue();
                    assertThat(configuration.isMapUnderscoreToCamelCase()).isTrue();
                    assertThat(configuration.isCacheEnabled()).isTrue();
                    assertThat(configuration.isLazyLoadingEnabled()).isFalse();
                    assertThat(configuration.getDefaultExecutorType()).isEqualTo(ExecutorType.SIMPLE);
                    assertThat(configuration.getDefaultStatementTimeout()).isNull();
                });
    }
}
