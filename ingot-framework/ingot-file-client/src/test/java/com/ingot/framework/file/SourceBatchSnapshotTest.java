package com.ingot.framework.file;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>签名批查的引用和授权共用快照，已消费的委托不能因回滚而重放。</p>
 * @author jy
 * @since 1.0.0
 */
class SourceBatchSnapshotTest {
    private static final String PATH = "/inner/file/v1/access/batch";
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final Actor actor = new Actor("TENANT", "43", "1", "2", "USER", "tenant");
    private final Item item = new Item("ref", "file", ImageUse.TENANT_MEMBER, "43", "1001", "avatar", 1);
    private final SourceImages access = mock(SourceImages.class);
    private final MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH);
    private final DriverManagerDataSource ds = new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    private final JdbcTemplate db = new JdbcTemplate(ds);
    private final DataSourceTransactionManager manager = new DataSourceTransactionManager(ds);
    private final byte[] secret = randomKey();
    private final FileClient signer = new FileClient("file", "iam", secret, Clock.systemUTC());
    private SourceFiles source;
    private byte[] payload;

    private static byte[] randomKey() {
        var bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    @BeforeEach
    void setup() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("file-binding.sql")).execute(ds);
        var key = new Key("iam", item.resource(), "43", item.targetId(), item.field());
        db.update("INSERT INTO fw_file_reference(key_hash,business_key,generation,ref_id,file_id) VALUES(?,?,?,?,?)",
                "a".repeat(64), json.writeValueAsString(key), 1, item.refId(), item.fileId());
        request.addHeader("Authorization", "Bearer fixture");
        when(access.source()).thenReturn("iam");
        var encoder = Base64.getEncoder();
        source = new SourceFiles(access, db, manager, json, URI.create("http://127.0.0.1:1"),
                encoder.encodeToString(randomKey()), encoder.encodeToString(randomKey()), encoder.encodeToString(secret));
        payload = json.writeValueAsBytes(Map.of("action", "THUMBNAIL", "variant", "SMALL", "items", List.of(item)));
    }

    @AfterEach
    void close() {
        source.close();
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        assertFalse(TransactionSynchronizationManager.hasResource(ds));
    }

    private FileClient.Proof proof() {
        return signer.sign(PATH, payload, new RemoteFileSource.Identity(actor, request.getHeader("Authorization")).binding());
    }

    private Decision invoke(FileClient.Proof proof) throws Exception {
        try (var context = mockStatic(FileActor.class)) {
            context.when(FileActor::current).thenReturn(actor);
            var body = source.delegate(request, payload, proof.caller(), proof.timestamp(), proof.nonce(), proof.signature());
            return json.treeToValue(json.valueToTree(body.getBody()).at("/data/items/0"), Decision.class);
        }
    }

    @Test
    void replacementCommitsBetweenReferenceReadAndPermissionEvaluation() throws Exception {
        var until = Instant.now().plusSeconds(30);
        when(access.read(actor, List.of(item), false, false)).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
            assertEquals(TransactionDefinition.ISOLATION_REPEATABLE_READ,
                    TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
            var writer = new TransactionTemplate(manager);
            writer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            writer.executeWithoutResult(status -> assertEquals(1, db.update(
                    "UPDATE fw_file_reference SET generation=2,ref_id='replacement' WHERE ref_id='ref'")));
            assertEquals(1L, db.queryForObject("SELECT generation FROM fw_file_reference", Long.class));
            return new SourceImages.Read(Set.of(item.refId()), until);
        });
        assertEquals(new Decision("ref", "ALLOW", until), invoke(proof()));
        assertEquals(new Decision("ref", "DENY", null), invoke(proof()));
        verify(access, times(1)).read(actor, List.of(item), false, false);
    }

    @Test
    void permissionFailureRollsBackOnlySnapshot() throws Exception {
        when(access.read(actor, List.of(item), false, false))
                .thenThrow(new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE))
                .thenThrow(new BizException("Denied", "业务拒绝"));
        var original = proof();
        assertEquals(503, assertThrows(ImageWriteAdvice.Problem.class, () -> invoke(original)).status);
        assertEquals(403, assertThrows(ImageWriteAdvice.Problem.class, () -> invoke(original)).status);
        assertEquals(new Decision("ref", "DENY", null), invoke(proof()));
    }
}
