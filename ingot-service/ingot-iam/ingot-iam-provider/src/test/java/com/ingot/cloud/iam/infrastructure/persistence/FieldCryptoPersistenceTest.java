package com.ingot.cloud.iam.infrastructure.persistence;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamTenantMemberEntity;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamTenantMemberMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.iam.application.social.SocialConfigTransfer;
import com.ingot.cloud.iam.application.social.model.SocialConfigInput;
import com.ingot.cloud.iam.configuration.IamFieldCryptoConfiguration;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamAccountEntity;
import com.ingot.cloud.iam.infrastructure.persistence.entity.SocialConfigEntity;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamAccountMapper;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamMemberWorkbookMapper;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.SocialConfigMapper;
import com.ingot.cloud.iam.infrastructure.social.SocialDetailsAssembler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>使用真实 Mapper 和合成密钥验证初装、写读、Wrapper、一次性文件和社交配置的双重投影。</p>
 * @author jy
 * @since 1.0.0
 */
class FieldCryptoPersistenceTest {
    @TempDir Path folder;

    @Test
    void accountAndArtifacts() throws Exception {
        String port = System.getenv("INGOT_FIELD_TEST_PORT");
        var source = port == null
                ? new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "")
                : new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + Integer.parseInt(port)
                    + "/field_iam?allowPublicKeyRetrieval=true&useSSL=false", "isolated", System.getenv("INGOT_FIELD_TEST_PASSWORD"));
        JdbcTemplate jdbc = new JdbcTemplate(source);
        if (port == null) schema(jdbc);
        var config = new IamFieldCryptoConfiguration();
        Path first = keys("a");
        assertThrows(IllegalStateException.class, () -> config.iamFieldCrypto(folder.resolve("missing"), jdbc));
        config.iamFieldCrypto(first, jdbc);
        assertTrue(jdbc.queryForObject("SELECT username FROM iam_account WHERE id=900001", String.class)
                .startsWith("F1.AES256GCM."));
        Path wrong = Files.writeString(folder.resolve("wrong"), Files.readString(first).replace(key(32, 3), key(32, 4)));
        assertThrows(IllegalStateException.class, () -> config.iamFieldCrypto(wrong, jdbc));
        var sm = config.iamFieldCrypto(keys("s"), jdbc);
        IamMybatisTestAccess.observeSql(source, sm);
        var mapper = IamMybatisTestAccess.mapper(source, IamAccountMapper.class);
        var queries = new AccountQueryRepository(sm, mapper);
        assertNotNull(queries.findByUsername("platform"));
        assertNull(queries.findByUsername("PLATFORM"));
        var account = new IamAccountEntity();
        account.setId(BigInteger.valueOf(22));
        account.setPhone("13900000123");
        account.setUsername(account.getPhone());
        account.setPasswordHash("synthetic-hash");
        account.setEmail("A@Example.net");
        assertEquals(1, mapper.insert(account));
        assertEquals("13900000123", account.getPhone());
        var raw = jdbc.queryForMap("SELECT username,phone,email,username_idx,phone_idx FROM iam_account WHERE id=22");
        for (String column : new String[]{"username", "phone", "email"}) {
            assertTrue(raw.get(column).toString().startsWith("F1.SM4GCM."));
        }
        assertNotEquals(raw.get("username_idx"), raw.get("phone_idx"));
        assertEquals(account.getEmail(), queries.findByPhone(account.getPhone()).getEmail());
        assertEquals(account.getPhone(), queries.findByEmail("a@example.net").getPhone());
        var credentials = new AccountCredentialRepository(sm, mapper, null, null, null);
        assertEquals(22, credentials.findByLogin(account.getPhone()).orElseThrow().id());
        assertEquals(900001, credentials.findByLogin("platform").orElseThrow().id());
        assertTrue(credentials.findByLogin("0123").isEmpty());
        assertEquals(account.getPhone(), mapper.lock(account.getId()).getPhone());
        assertEquals(1, new AccountWriteRepository(sm, mapper, () -> 100L).updateContacts(22, "13900000234", "", 0L));
        assertNull(queries.findByPhone("13900000123"));
        assertNull(queries.findByPhone("13900000234").getEmail());
        assertNull(jdbc.queryForObject("SELECT email_idx FROM iam_account WHERE id=22", String.class));
        if (port != null) jdbc.update("INSERT INTO iam_tenant(id,name) VALUES(8,'first'),(9,'second')");
        var members = IamMybatisTestAccess.mapper(source, IamTenantMemberMapper.class);
        for (long owner : new long[]{8, 9}) {
            var row = new IamTenantMemberEntity();
            row.setId(BigInteger.valueOf(owner));
            row.setAccountId(account.getId());
            row.setDisplayName("test");
            row.setTenantId(BigInteger.valueOf(owner));
            row.setPhone(account.getPhone());
            members.insert(row);
            var selected = members.selectOne(Wrappers.<IamTenantMemberEntity>lambdaQuery()
                    .eq(IamTenantMemberEntity::getTenantId, owner)
                    .func(w -> sm.eq(w, IamTenantMemberEntity::getPhone, owner, account.getPhone())));
            assertEquals(row.getPhone(), selected.getPhone());
        }
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(DISTINCT phone_idx) FROM iam_tenant_member", Integer.class));
        assertEquals(0, members.selectCount(Wrappers.<IamTenantMemberEntity>lambdaQuery()
                .eq(IamTenantMemberEntity::getTenantId, 8)
                .func(w -> sm.eq(w, IamTenantMemberEntity::getPhone, 9, account.getPhone()))));
        var socials = IamMybatisTestAccess.mapper(source, SocialConfigMapper.class);
        var social = new SocialConfigEntity();
        social.setAppId("app");
        social.setAppSecret("synthetic-secret");
        socials.insert(social);
        assertTrue(jdbc.queryForObject("SELECT app_secret FROM iam_social_config WHERE id=?", String.class,
                social.getId()).startsWith("F1.SM4GCM."));
        var rename = new SocialConfigEntity();
        rename.setId(social.getId());
        rename.setName("renamed");
        assertEquals(1, socials.updateById(rename));
        var read = socials.selectById(social.getId());
        assertEquals(social.getAppSecret(), SocialDetailsAssembler.toDTO(read).getAppSecret());
        var json = new ObjectMapper().findAndRegisterModules();
        var page = json.valueToTree(SocialConfigTransfer.toRecord(read));
        assertTrue(page.get("secretConfigured").asBoolean());
        assertFalse(page.has("appSecret"));
        assertThrows(java.io.IOException.class, () -> json.readValue("{\"appSecret\":null}", SocialConfigInput.class));
        assertNull(json.readValue("{}", SocialConfigInput.class).getAppSecret());
        var input = json.readValue("{\"appSecret\":\"new-value\"}", SocialConfigInput.class);
        assertEquals("new-value", input.getAppSecret());
        assertFalse(json.valueToTree(input).has("appSecret"));
        jdbc.update("""
                INSERT INTO iam_member_workbook
                (id,tenant_id,actor_member_id,kind,mode,status,tenant_version,created_at,expires_at)
                VALUES(1,8,9,'IMPORT','CREATE','RUNNING','1',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        var files = new MemberWorkbookRepository(sm, IamMybatisTestAccess.mapper(source, IamMemberWorkbookMapper.class));
        byte[] content = {0, 1, 2, -1, -10};
        assertTrue(files.markSucceeded(8, 1, null, "{}", content, null, content, LocalDateTime.now()));
        assertFalse(Arrays.equals(content, jdbc.queryForObject("SELECT password_file FROM iam_member_workbook", byte[].class)));
        assertArrayEquals(content, files.findOwned(8, 9, 1).getWorkbook());
        assertNull(files.consumePasswords(7, 1));
        assertArrayEquals(content, files.consumePasswords(8, 1));
        assertNull(files.consumePasswords(8, 1));
        assertNull(jdbc.queryForObject("SELECT password_file FROM iam_member_workbook", byte[].class));
        // 从独立副本重启，核验先前 AES 种子与新写的 SM4 行均可读取。
        var restored = config.iamFieldCrypto(Files.copy(first, folder.resolve("restored.json")), jdbc);
        assertEquals(account.getUsername(), restored.read(IamAccountEntity::getUsername, null, 22, raw.get("username").toString()));
        jdbc.update("UPDATE iam_account SET phone_idx=? WHERE id=22", raw.get("phone_idx"));
        assertThrows(IllegalStateException.class, () -> queries.findByPhone("13900000123"));
        jdbc.update("UPDATE iam_account SET phone=username WHERE id=22");
        assertThrows(RuntimeException.class, () -> queries.find(22));
    }

    private Path keys(String active) throws Exception {
        return Files.writeString(folder.resolve(active), """
                {"scope":"test","domain":"iam","active":"%s","indexId":"i","indexKey":"%s",
                 "keys":{"a":{"suite":"AES256GCM","key":"%s"},"s":{"suite":"SM4GCM","key":"%s"}}}
                """.formatted(active, key(32, 3), key(32, 1), key(16, 2)));
    }

    private String key(int length, int seed) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) seed);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private void schema(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE fw_security_account_lock_state(user_id BIGINT,user_type VARCHAR(20),
                    pending_auto_lock_id VARCHAR(64), UNIQUE(user_id,user_type))
                """);
        jdbc.execute("""
                CREATE TABLE iam_account(id BIGINT PRIMARY KEY, username VARCHAR(1024), username_idx CHAR(64) UNIQUE,
                phone VARCHAR(1024),phone_idx CHAR(64),email VARCHAR(1024),email_idx CHAR(64),password_hash VARCHAR(300),
                version BIGINT DEFAULT 0, enabled BOOLEAN DEFAULT TRUE,must_change_password BOOLEAN,
                password_changed_at TIMESTAMP, password_grace_state VARCHAR(16384),last_login_at TIMESTAMP,deleted_at TIMESTAMP,updated_at TIMESTAMP,created_at TIMESTAMP)
                """);
        jdbc.execute("""
                CREATE TABLE iam_tenant_member(id BIGINT PRIMARY KEY,tenant_id BIGINT,account_id BIGINT,display_name VARCHAR(64),
                avatar VARCHAR(64),phone VARCHAR(1024),phone_idx CHAR(64),email VARCHAR(1024),email_idx CHAR(64),
                status VARCHAR(16) DEFAULT 'ACTIVE',version BIGINT DEFAULT 0,created_at TIMESTAMP,updated_at TIMESTAMP)
                """);
        jdbc.update("INSERT INTO iam_account(id,username) VALUES (900001,'platform')");
        jdbc.execute("""
                CREATE TABLE iam_social_config(id BIGINT PRIMARY KEY, tenant_id BIGINT, app_id VARCHAR(64), app_secret VARCHAR(1024),
                redirect_url VARCHAR(128),name VARCHAR(20),type VARCHAR(20),status CHAR(1),
                created_at TIMESTAMP, updated_at TIMESTAMP, deleted_at TIMESTAMP)
                """);
        jdbc.execute("""
                CREATE TABLE iam_member_workbook(id BIGINT PRIMARY KEY,tenant_id BIGINT,actor_member_id BIGINT,kind VARCHAR(20),
                mode VARCHAR(20),status VARCHAR(32),tenant_version VARCHAR(32),member_ids VARCHAR(128),result VARCHAR(128),
                workbook BLOB,error_report BLOB,password_file BLOB,password_downloaded BOOLEAN DEFAULT FALSE,
                failure_reason VARCHAR(64),created_at TIMESTAMP,completed_at TIMESTAMP,expires_at TIMESTAMP)
                """);
    }
}
