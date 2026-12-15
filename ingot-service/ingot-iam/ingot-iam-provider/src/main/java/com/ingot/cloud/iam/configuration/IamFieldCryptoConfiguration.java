package com.ingot.cloud.iam.configuration;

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
 * <p>装配 IAM 专属密钥环，在 Mapper 接流前处理唯一的初装种子并验证登录名索引。</p>
 * @author jy
 * @since 1.0.0
 */
@Configuration(proxyBeanMethods = false)
public class IamFieldCryptoConfiguration {
    private static final long SEED_ID = 900001L;
    private static final String SEED_NAME = "platform";
    private static final FieldCrypto.Column USERNAME = new FieldCrypto.Column("iam_account", "username", null);

    /** 防止 Mapper 的 DEBUG 参数日志记录密文、摘要和凭证。 */
    @Bean
    public ConfigurationCustomizer protectMapperParameters() {
        return configuration -> configuration.setLogImpl(NoLoggingImpl.class);
    }

    /** 缺少材料、旧表结构、密钥不匹配时拒绝启动。只允许固定种子做首次条件更新。 */
    @Bean
    public FieldCryptoInterceptor iamFieldCrypto(@Value("${INGOT_IAM_FIELD_KEYS}") Path path, JdbcTemplate jdbc) {
        var crypto = FieldCrypto.load(path, "iam");
        jdbc.update("UPDATE iam_account SET username=?,username_idx=?,updated_at=updated_at "
                        + "WHERE id=? AND username=? AND username_idx IS NULL",
                crypto.encrypt(USERNAME, SEED_ID, SEED_NAME.getBytes(StandardCharsets.UTF_8)),
                crypto.index(USERNAME, SEED_NAME), SEED_ID, SEED_NAME);
        jdbc.query("SELECT id,username,username_idx FROM iam_account ORDER BY id LIMIT 1", rs -> {
            var name = new String(crypto.decrypt(USERNAME, rs.getLong(1), rs.getString(2)), StandardCharsets.UTF_8);
            if (!crypto.index(USERNAME, name).equals(rs.getString(3))) {
                throw new IllegalStateException("IAM 字段索引与密钥不匹配");
            }
        });
        return new FieldCryptoInterceptor(crypto);
    }
}
