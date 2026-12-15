package com.ingot.cloud.member;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer;
import com.ingot.framework.data.mybatis.crypto.FieldCryptoInterceptor;
import com.ingot.framework.security.data.FieldCrypto;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * <p>装配 Member 专属字段密钥环并核对已写入的登录名索引。</p>
 * @author jy
 * @since 1.0.0
 */
@Configuration(proxyBeanMethods = false)
public class MemberFieldCryptoConfiguration {
    private static final FieldCrypto.Column USERNAME = new FieldCrypto.Column("member_user", "username", null);

    /** 防止 Mapper 的 DEBUG 参数日志记录密文、摘要和凭证。 */
    @Bean
    public ConfigurationCustomizer protectMapperParameters() {
        return configuration -> configuration.setLogImpl(NoLoggingImpl.class);
    }

    /** 独立的服务材料，错误时阻止启动。 */
    @Bean
    public FieldCryptoInterceptor memberFieldCrypto(@Value("${INGOT_MEMBER_FIELD_KEYS}") Path path, JdbcTemplate jdbc) {
        var crypto = FieldCrypto.load(path, "member");
        jdbc.query("SELECT id,username,username_idx FROM member_user ORDER BY id LIMIT 1", rs -> {
            var name = new String(crypto.decrypt(USERNAME, rs.getLong(1), rs.getString(2)), StandardCharsets.UTF_8);
            if (!crypto.index(USERNAME, name).equals(rs.getString(3))) {
                throw new IllegalStateException("Member 字段索引与密钥不匹配");
            }
        });
        return new FieldCryptoInterceptor(crypto);
    }
}
