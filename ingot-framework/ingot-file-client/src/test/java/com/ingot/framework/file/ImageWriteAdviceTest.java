package com.ingot.framework.file;

import java.net.URI;
import java.time.Instant;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.commons.model.iam.ImageUploadPurpose;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * <p>从 MVC 原始键到事务核销和查单，测试 DTO 别名、关停、身份隔离与重复提交。</p>
 * @author jy
 * @since 1.0.0
 */
class ImageWriteAdviceTest {
    private static final String PATH="/v1/tenant/members/42";
    private static final String OP=UUID.randomUUID().toString();
    private static final String UPLOAD=UUID.randomUUID().toString();
    private static final String BODY="{\"avatarUploadId\":\""+UPLOAD+"\"}";
    private static final ImageUploadPurpose PURPOSE=ImageUploadPurpose.TENANT_MEMBER_UPDATE;

    @RestController
    static class Member {
        final TransactionTemplate tx;
        String avatar;
        Member(TransactionTemplate tx) { this.tx=tx; }

        @PatchMapping(PATH)
        public void update(@RequestBody Map<String,Object> body) {
            assertFalse(body.containsKey("avatarUploadId"));
            assertEquals(body.containsKey("avatar"),ImageWriteAdvice.supplied());
            avatar=tx.execute(status->ImageWriteAdvice.bind(PURPOSE,"42",avatar));
        }
    }

    private String secret() {
        byte[] bytes=new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Test void oneOperationOneEventAndNoReplay() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("file-binding.sql")).execute(ds);
        var db=new JdbcTemplate(ds);
        var manager=new DataSourceTransactionManager(ds);
        var access=mock(SourceImages.class);
        when(access.source()).thenReturn("iam");
        var actor=new Actor("TENANT","43","1","2","USER","tenant");
        var beans=new DefaultListableBeanFactory();
        var member=new Member(new TransactionTemplate(manager));
        var json=new ObjectMapper().findAndRegisterModules();
        try (var identity=mockStatic(FileActor.class);
             var source=new SourceFiles(access,db,manager,json,URI.create("http://127.0.0.1:1"),secret(),secret(),secret())) {
            identity.when(FileActor::current).thenReturn(actor);
            var advice=new ImageWriteAdvice(beans.getBeanProvider(SourceFiles.class));
            var mvc=MockMvcBuilders.standaloneSetup(member,source).setControllerAdvice(advice).build();
            mvc.perform(patch(PATH).contentType("application/json").content("{}")).andExpect(status().isServiceUnavailable());
            beans.registerSingleton("source",source);
            var use=ImageUse.of(PURPOSE);
            source.bindings.register(new Registration(OP,UPLOAD,UUID.randomUUID().toString(),actor.key(),
                    use.grant(actor,"42").ownerKey(),"43",use.code(),"42",Instant.now().plusSeconds(300),"digest"));
            mvc.perform(patch(PATH).contentType("application/json").header("Idempotency-Key",OP).content(BODY))
                    .andExpect(status().isOk());
            String first=member.avatar;
            assertTrue(ImageCommand.validId(first));
            mvc.perform(patch(PATH).contentType("application/json").header("Idempotency-Key",OP).content(BODY))
                    .andExpect(status().isConflict());
            mvc.perform(patch(PATH).contentType("application/json").header("Idempotency-Key",OP).content("{}"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IdempotencyConflict"));
            mvc.perform(get("/v1/file-operations/"+OP)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.state").value("COMMITTED"));
            mvc.perform(patch(PATH).contentType("application/json").header("Idempotency-Key",UUID.randomUUID()).content("{}"))
                    .andExpect(status().isOk());
            assertEquals(first,member.avatar);
            for (int i=0;i<2;i++) mvc.perform(patch(PATH).contentType("application/json")
                    .header("Idempotency-Key",UUID.randomUUID()).content("{\"avatar\":null}")).andExpect(status().isOk());
            assertNull(member.avatar);
            assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM fw_file_outbox",Integer.class));
            verify(access,times(3)).requireWrite(use,"42");
            identity.when(FileActor::current).thenReturn(new Actor("TENANT","43","7","8","USER","tenant"));
            mvc.perform(get("/v1/file-operations/"+OP)).andExpect(status().isNotFound());
        }
    }
}
