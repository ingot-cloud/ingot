package com.ingot.framework.feign;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import feign.Client;
import feign.Logger;
import feign.Request;
import feign.Response;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.http.HttpMessageConverters;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.cloud.openfeign.FeignLoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.FileSystemResource;
import org.springframework.web.bind.annotation.GetMapping;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <p>加载仓库 Nacos YAML 并真正创建 Feign 代理，验证超时及敏感日志覆盖。</p>
 * @author jy
 * @since 1.0.0
 */
class NacosFeignConfigurationTest {
    @Test
    void yamlOptionsAndSensitiveContextOverridesReachActualFeignClients() {
        RecordingClient transport = new RecordingClient();
        Map<Class<?>, Integer> logged = new HashMap<>();
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(org.springframework.cloud.openfeign.FeignAutoConfiguration.class))
                .withUserConfiguration(Clients.class)
                .withBean(Client.class, () -> transport)
                .withBean(HttpMessageConverters.class, HttpMessageConverters::new)
                .withBean(FeignLoggerFactory.class, () -> type -> new Logger() {
                    @Override protected void log(String configKey, String format, Object... args) {
                        logged.merge(type, 1, Integer::sum);
                    }
                })
                .withInitializer(application -> {
                    Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
                    while (!root.resolve("settings.gradle").toFile().exists()) root = root.getParent();
                    try {
                        var loader = new YamlPropertySourceLoader();
                        loader.load("repository-bff-nacos", new FileSystemResource(root.resolve("nacos/DEV_GROUP/in-service-bff.yml")))
                                .forEach(source -> application.getEnvironment().getPropertySources().addLast(source));
                        loader.load("repository-common-nacos", new FileSystemResource(root.resolve("nacos/DEV_GROUP/in-common.yml")))
                                .forEach(source -> application.getEnvironment().getPropertySources().addLast(source));
                    } catch (IOException exception) { throw new IllegalStateException(exception); }
                })
                .withPropertyValues("spring.cloud.openfeign.client.config.default.loggerLevel=FULL")
                .run(application -> {
                    assertThat(application).hasNotFailed();
                    assertThat(application.getBean(Ordinary.class).read()).isEqualTo("ok");
                    assertThat(logged.getOrDefault(Ordinary.class, 0)).isPositive();
                    for (Class<? extends ReadApi> type : java.util.List.of(Token.class, Session.class, Organization.class, Ledger.class)) {
                        assertThat(application.getBean(type).read()).isEqualTo("ok");
                        assertThat(logged.getOrDefault(type, 0)).isZero();
                    }
                    assertThat(transport.options.connectTimeoutMillis()).isEqualTo(5000);
                    assertThat(transport.options.readTimeoutMillis()).isEqualTo(10000);
                    assertThat(transport.calls).isEqualTo(5);
                });
    }

    /** 只在测试中替代网络，捕获真实 Feign 代理传入的 Options。 */
    private static final class RecordingClient implements Client {
        private Request.Options options;
        private int calls;
        @Override public Response execute(Request request, Request.Options options) {
            this.options = options; calls++;
            return Response.builder().request(request).status(200).headers(Map.of())
                    .body("ok", StandardCharsets.UTF_8).build();
        }
    }

    /** 代理共享的 HTTP 契约。 */
    interface ReadApi {
        /** 执行一次只读测试调用。 */
        @GetMapping("/configuration-fixture") String read();
    }
    /** 普通客户端允许显式调高日志。 */
    @FeignClient(name = "ordinary", contextId = "ordinary", url = "http://configuration.invalid")
    interface Ordinary extends ReadApi { }
    /** OAuth token 调用不得记录凭据。 */
    @FeignClient(name = "token", contextId = "RemoteAuthTokenService", url = "http://configuration.invalid")
    interface Token extends ReadApi { }
    /** 会话调用不得记录凭据。 */
    @FeignClient(name = "session", contextId = "RemoteAuthSessionService", url = "http://configuration.invalid")
    interface Session extends ReadApi { }
    /** 组织签发调用不得记录凭据。 */
    @FeignClient(name = "organization", contextId = "organizationSessionService", url = "http://configuration.invalid")
    interface Organization extends ReadApi { }
    /** 账本调用不得记录凭据。 */
    @FeignClient(name = "ledger", contextId = "bffSessionLedger", url = "http://configuration.invalid")
    interface Ledger extends ReadApi { }

    /** 注册实际 Feign 代理，避免只对配置字符串做断言。 */
    @Configuration(proxyBeanMethods = false)
    @EnableFeignClients(clients = {Ordinary.class, Token.class, Session.class, Organization.class, Ledger.class})
    static class Clients { }
}
