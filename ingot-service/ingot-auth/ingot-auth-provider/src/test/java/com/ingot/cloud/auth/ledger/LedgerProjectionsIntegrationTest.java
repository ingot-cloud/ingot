package com.ingot.cloud.auth.ledger;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.security.oauth2.server.authorization.OnlineToken;
import com.ingot.framework.security.oauth2.server.authorization.authentication.AuthenticatedMemberBinder;
import com.ingot.framework.security.oauth2.server.authorization.session.concurrency.SessionConcurrencyRule;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.client.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * <p>真实MySQL与Redis验证非敏感派生索引、绝对截止及旧任务重读；不作为真实账号签发证据。</p>
 * @author jy
 * @since 1.0.0
 */
@EnabledIfEnvironmentVariable(named="TIME_TEST_REDIS_HOST", matches=".+")
class LedgerProjectionsIntegrationTest extends LedgerMysqlFixture {
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private LedgerProjections projections;
    private LedgerAuthorizations authorizations;
    private String sid, root, operation, app, key;
    private Instant cutoff;
    @BeforeEach void fixture() {
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(System.getenv("TIME_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TIME_TEST_REDIS_PORT")))); factory.afterPropertiesSet(); factory.start();
        redis = new StringRedisTemplate(factory);
        var client = RegisteredClient.withId("registered").clientId("client").clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).redirectUri("https://example.test").build();
        var clients = new InMemoryRegisteredClientRepository(client); var codec = new LedgerAuthorizationCodec(clients);
        authorizations = new LedgerAuthorizations(ledger, codec, clients, mock(AuthenticatedMemberBinder.class), ignored -> SessionConcurrencyRule.unlimited(), Set.of());
        projections = new LedgerProjections(ledger, authorizations, codec, redis, INCARNATION);
        sid = "private-sid-" + UUID.randomUUID(); root = UUID.randomUUID().toString(); operation = UUID.randomUUID().toString(); app = "fixture-" + UUID.randomUUID();
        cutoff = Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MILLIS);
        var oauth = OAuth2Authorization.withRegisteredClient(client).id(sid).principalName("fixture")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).attribute(LedgerAuthorizations.OPERATION, operation)
                .token(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "private-fixture-access", Instant.now(), cutoff)).build();
        var online = OnlineToken.builder().sid(sid).userId(1L).clientId("client").expiresAt(cutoff).build();
        var transaction = new LoginTransaction(); transaction.setAppId(app); transaction.setTransactionId(operation); transaction.setStage(BffLoginStage.COMPLETED);
        var data = new LedgerOperationData(); data.setTransactionJson(new LedgerBffCodec().encode(transaction));
        ledger.transaction(tx -> {
            tx.insert(LedgerTable.OPERATION, new LedgerEntry(operation, 0, cutoff, new LedgerOperationCodec().encode(data), Map.of()));
            tx.insert(LedgerTable.CONTEXT, new LedgerEntry(root, 0, cutoff, "{}", Map.of(LedgerField.STATUS, LedgerLifecycle.ACTIVE.getValue(), LedgerField.CURRENT_SID, sid, LedgerField.GENERATION, "0")));
            tx.insert(LedgerTable.SESSION, new LedgerEntry(sid, 0, cutoff, codec.encode(oauth, online), Map.of(LedgerField.ROOT_ID, root, LedgerField.STATUS, LedgerLifecycle.ACTIVE.getValue(), LedgerField.GENERATION, "0")));
            return null;
        });
        key = LedgerProjections.KEY_PREFIX + "{" + app + "}:projection:" + INCARNATION + ":" + operation;
    }
    @AfterEach void cleanupProjection() { if (redis != null && key != null) redis.delete(key); if (factory != null) factory.destroy(); }
    @Test void derivedDocumentContainsNoCredentialsAndUsesAbsoluteOriginalExpiry() {
        projections.deliver(LedgerProjections.OUTBOX_PREFIX + sid);
        String document = redis.opsForValue().get(key); assertNotNull(document);
        for (String secret : List.of(sid, "private-fixture-access")) assertFalse(document.contains(secret));
        assertTrue(document.contains("ACTIVE")); assertTrue(document.contains(INCARNATION));
        Long deadline = redis.execute(new DefaultRedisScript<>("return redis.call('PEXPIRETIME',KEYS[1])", Long.class), List.of(key));
        assertEquals(cutoff.toEpochMilli(), deadline);
    }
    @Test void staleTaskRereadsCurrentStateAndRedisCannotRestoreAnInvalidSession() {
        projections.deliver(LedgerProjections.OUTBOX_PREFIX + sid); assertTrue(authorizations.session(sid).isPresent());
        ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.SESSION, sid, true).orElseThrow(); var fields = new EnumMap<LedgerField, String>(LedgerField.class); fields.putAll(row.fields());
            fields.put(LedgerField.STATUS, LedgerLifecycle.RETIRED.getValue());
            assertTrue(tx.compareAndSet(LedgerTable.SESSION, row.version(), new LedgerEntry(sid, 1, row.expiresAt(), row.payload(), fields))); return null;
        });
        assertTrue(authorizations.session(sid).isEmpty()); projections.deliver(LedgerProjections.OUTBOX_PREFIX + sid);
        assertTrue(redis.opsForValue().get(key).contains("RETIRED"));
        redis.opsForValue().set(key, "{\"state\":\"ACTIVE\",\"revision\":\"0\"}");
        assertTrue(authorizations.session(sid).isEmpty());
        projections.deliver(LedgerProjections.OUTBOX_PREFIX + sid); assertTrue(redis.opsForValue().get(key).contains("RETIRED"));
    }
}
