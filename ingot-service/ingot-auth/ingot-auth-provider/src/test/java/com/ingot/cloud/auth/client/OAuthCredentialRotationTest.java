package com.ingot.cloud.auth.client;

import java.sql.DriverManager;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>验证机密客户端换发后旧摘要失效，公开客户端仍使用无密钥模式。</p>
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named = "LEDGER_TEST_JDBC_URL", matches = ".+/ingot_ledger_test.*")
class OAuthCredentialRotationTest {
    @Test
    void replaceOnlyConfidentialCredential() throws Exception {
        try (var connection = DriverManager.getConnection(System.getenv("LEDGER_TEST_JDBC_URL"), "root",
                System.getenv("LEDGER_TEST_JDBC_PASSWORD"))) {
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            jdbc.execute("""
                    CREATE TEMPORARY TABLE oauth2_registered_client (
                      id VARCHAR(100) PRIMARY KEY, client_id VARCHAR(100), client_id_issued_at DATETIME(6),
                      client_secret VARCHAR(255), client_secret_expires_at DATETIME(6), client_name VARCHAR(200),
                      client_authentication_methods TEXT, authorization_grant_types TEXT, redirect_uris TEXT,
                      post_logout_redirect_uris TEXT, scopes TEXT, client_settings TEXT, token_settings TEXT,
                      deleted_at DATETIME(6))
                    """);
            var repository = new InJdbcRegisteredClientRepository(jdbc);
            var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
            String old = UUID.randomUUID().toString();
            String fresh = UUID.randomUUID().toString();
            var confidential = RegisteredClient.withId("probe").clientId("probe").clientName("probe")
                    .clientSecret(old).clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                    .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS).scope("probe").build();
            var browser = RegisteredClient.withId("browser").clientId("browser").clientName("browser")
                    .clientAuthenticationMethod(ClientAuthenticationMethod.NONE).redirectUri("https://example.invalid/auth")
                    .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).scope("probe").build();
            repository.save(browser);
            repository.save(confidential);
            assertTrue(encoder.matches(old, repository.findByClientId("probe").getClientSecret()));
            repository.save(RegisteredClient.from(confidential).clientSecret(fresh).build());
            String stored = repository.findByClientId("probe").getClientSecret();
            assertFalse(encoder.matches(old, stored));
            assertTrue(encoder.matches(fresh, stored));
            assertNull(repository.findByClientId("browser").getClientSecret());
            assertTrue(repository.findByClientId("browser").getClientAuthenticationMethods().contains(ClientAuthenticationMethod.NONE));
        }
    }
}
