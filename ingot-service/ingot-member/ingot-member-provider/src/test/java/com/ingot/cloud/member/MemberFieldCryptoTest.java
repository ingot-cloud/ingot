package com.ingot.cloud.member;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.ingot.cloud.member.api.model.domain.MemberUser;
import com.ingot.cloud.member.mapper.MemberUserMapper;
import com.ingot.framework.data.mybatis.config.MybatisPlusConfig;
import com.ingot.framework.data.mybatis.scope.config.DataScopeProperties;
import com.ingot.framework.tenant.properties.TenantProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>对照数据库原值验证会员写入、手机号精确与尾号检索、查重和更新。</p>
 * @author jy
 * @since 1.0.0
 */
class MemberFieldCryptoTest {
    @Test
    void memberSearch(@TempDir Path folder) throws Exception {
        String port = System.getenv("INGOT_FIELD_TEST_PORT");
        var source = port == null
                ? new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "")
                : new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + Integer.parseInt(port)
                    + "/field_member?allowPublicKeyRetrieval=true&useSSL=false", "isolated", System.getenv("INGOT_FIELD_TEST_PASSWORD"));
        var jdbc = new JdbcTemplate(source);
        if (port == null) jdbc.execute("""
                CREATE TABLE member_user(id BIGINT PRIMARY KEY, username VARCHAR(1024), username_idx CHAR(64) UNIQUE,
                phone VARCHAR(1024),phone_idx CHAR(64),phone_last4_idx CHAR(64),email VARCHAR(1024),email_idx CHAR(64),
                password VARCHAR(300),version BIGINT DEFAULT 0,enabled BOOLEAN DEFAULT TRUE,must_change_pwd BOOLEAN,
                password_changed_at TIMESTAMP,nickname VARCHAR(128),avatar VARCHAR(128),locked BOOLEAN,last_login_ip VARCHAR(48),
                last_login_at TIMESTAMP,deleted_at TIMESTAMP,updated_at TIMESTAMP,created_at TIMESTAMP)
                """);
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 1);
        Path path = Files.writeString(folder.resolve("member.json"), """
                {"scope":"test","domain":"member","active":"a","indexId":"i","indexKey":"%s",
                 "keys":{"a":{"suite":"AES256GCM","key":"%s"}}}
                """.formatted(Base64.getEncoder().encodeToString(key), Base64.getEncoder().encodeToString(new byte[32])));
        var config = new MemberFieldCryptoConfiguration();
        var fields = config.memberFieldCrypto(path, jdbc);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        var configuration = new MybatisConfiguration();
        config.protectMapperParameters().customize(configuration);
        assertEquals(org.apache.ibatis.logging.nologging.NoLoggingImpl.class, configuration.getLogImpl());
        configuration.setMapUnderscoreToCamelCase(true);
        factory.setConfiguration(configuration);
        var global = new GlobalConfig();
        global.setDbConfig(new GlobalConfig.DbConfig().setLogicNotDeleteValue("null").setLogicDeleteValue("now()"));
        factory.setGlobalConfig(global);
        factory.setPlugins(new MybatisPlusConfig().mybatisPlusInterceptor(new TenantProperties(), new DataScopeProperties()), fields);
        factory.afterPropertiesSet();
        var sessions = factory.getObject();
        sessions.getConfiguration().addMapper(MemberUserMapper.class);
        var users = new SqlSessionTemplate(sessions).getMapper(MemberUserMapper.class);
        for (String number : new String[]{"13900000123", "13900010123"}) {
            var user = new MemberUser();
            user.setPhone(number);
            user.setUsername(number);
            user.setPassword("test-hash");
            users.insert(user);
            assertNotNull(user.getId());
            assertEquals(number, user.getPhone());
            assertNull(user.getPhoneIdx());
            assertTrue(jdbc.queryForObject("SELECT phone FROM member_user WHERE id=?", String.class, user.getId())
                    .startsWith("F1.AES256GCM."));
        }
        config.memberFieldCrypto(path, jdbc);
        assertEquals(2, users.selectCount(Wrappers.<MemberUser>lambdaQuery()
                .func(w -> fields.lastFour(w, MemberUser::getPhone, "0123"))));
        assertEquals(2, users.selectCount(Wrappers.<MemberUser>lambdaQuery()
                .func(w -> fields.in(w, MemberUser::getPhone, null, java.util.List.of("13900000123", "13900010123")))));
        assertThrows(IllegalArgumentException.class, () -> fields.in(Wrappers.lambdaQuery(), MemberUser::getPhone,
                null, java.util.List.of()));
        var page = users.selectPage(new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 1),
                Wrappers.<MemberUser>lambdaQuery().func(w -> fields.lastFour(w, MemberUser::getPhone, "0123")));
        assertEquals(2, page.getTotal());
        assertEquals(1, page.getRecords().size());
        assertTrue(page.getRecords().getFirst().getPhone().endsWith("0123"));
        var found = users.selectOne(Wrappers.<MemberUser>lambdaQuery()
                .func(w -> fields.eq(w, MemberUser::getPhone, null, "13900000123")));
        assertEquals("13900000123", found.getUsername());
        found.setPhone("13900009999");
        assertEquals(1, users.updateById(found));
        assertEquals(1, users.selectCount(Wrappers.<MemberUser>lambdaQuery()
                .func(w -> fields.lastFour(w, MemberUser::getPhone, "0123"))));
        assertEquals("13900009999", users.selectById(found.getId()).getPhone());
        assertThrows(IllegalArgumentException.class, () -> fields.lastFour(Wrappers.lambdaQuery(), MemberUser::getPhone, "123"));
        found.setId(null);
        assertThrows(org.springframework.dao.DuplicateKeyException.class, () -> users.insert(found));
        assertEquals("13900009999", found.getPhone());
    }
}
