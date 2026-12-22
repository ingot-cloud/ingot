package com.ingot.cloud.file;

import org.springframework.boot.context.properties.bind.DefaultValue;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.NumberSerializer;
import com.ingot.cloud.file.api.FileProtocol.Actor;
import com.ingot.cloud.file.api.FileProtocol.Upload;
import com.ingot.framework.commons.jackson.InJackson2ObjectMapperBuilderCustomizer;
import com.ingot.framework.oss.common.S3Client;
import com.ingot.framework.oss.minio.service.MinioService;
import com.ingot.framework.oss.rustfs.service.RustfsService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * <p>默认关闭。启用时显式选择一个存储，不能使用匿名或公共桶。</p>
 * @author jy
 * @since 1.0.0
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name="ingot.file.enabled", havingValue="true")
@EnableConfigurationProperties({FileConfiguration.Settings.class,FileConfiguration.Limits.class,FileConfiguration.Spaces.class})
class FileConfiguration {
    /** FC1 的字节计数是数值。默认 Long 字符串规则仍适用于业务标识。 */
    static final class ByteCountSerializer extends NumberSerializer {
        public ByteCountSerializer() { super(Long.class); }
    }

    interface UploadBytes {
        @JsonSerialize(using=ByteCountSerializer.class) long maxBytes();
        @JsonSerialize(using=ByteCountSerializer.class) long receivedBytes();
    }

    @Bean InJackson2ObjectMapperBuilderCustomizer uploadByteCounts() {
        return builder->builder.mixIn(Upload.class,UploadBytes.class);
    }

    /** 仅在服务端配置，单批和进程共享上限分别控制。 */
    @ConfigurationProperties("ingot.file.thumbnails")
    record Limits(@DefaultValue("8") int parallel,@DefaultValue("64") int threads,
                  @DefaultValue("128") int queue,@DefaultValue("128") int cacheMiB,
                  @DefaultValue("500") int getMillis,@DefaultValue("2000") int batchMillis) {
        Limits {
            if (parallel<1 || parallel>50 || threads<parallel || threads>256 || queue<1 || queue>1024 ||
                    cacheMiB<1 || cacheMiB>1024 || getMillis<1 || getMillis>batchMillis || batchMillis>10000)
                throw new IllegalArgumentException("缩略图资源预算无效");
        }
    }

    /** 入口与存储凭据由受管环境注入，禁止回显。 */
    @ConfigurationProperties("ingot.file")
    record Settings(String driver, String endpoint, String accessKey, String secretKey, String region,
                    String bucket, String edgeSecret) {
        Settings {
            if (edgeSecret == null || edgeSecret.length()<32 || bucket==null || !bucket.matches("[a-z0-9-]{3,63}"))
                throw new IllegalArgumentException("文件入口或私有空间未配置");
        }
        @Override public String toString() { return "FileSettings[redacted]"; }
    }

    /** <p>受管别名对应的私有存储驱动。</p> */
    enum Driver { MINIO, RUSTFS }

    /**
     * <p>配置仅允许由部署提供。关闭治理入口不撤销已经生效的容量限制。</p>
     * @param enabled 是否开放受管空间和配额管理，默认关闭
     * @param siteLimitBytes 单空间站点上限，默认使用浏览器可精确表达的最大整数字节数
     * @param buckets 同一受管端点的私有桶，限服务端解析
     * @param migrationEnabled 允许新建及推进迁移
     * @param multipartEnabled 允许分片上传
     * @param sharingEnabled 允许签发及使用分享
     * @param aliases 额外的受管配置名与允许的驱动，不含地址或凭据
     */
    @ConfigurationProperties("ingot.file.spaces")
    record Spaces(boolean enabled,@DefaultValue("9007199254740991") long siteLimitBytes,
                  java.util.Map<String,Driver> aliases,java.util.Map<String,String> buckets,
                  boolean migrationEnabled,boolean multipartEnabled,boolean sharingEnabled) {
        Spaces(boolean enabled,long siteLimitBytes,java.util.Map<String,Driver> aliases) {
            this(enabled,siteLimitBytes,aliases,java.util.Map.of(),false,false,false);
        }
        @org.springframework.boot.context.properties.bind.ConstructorBinding
        Spaces {
            buckets=buckets==null?java.util.Map.of():java.util.Map.copyOf(buckets);
            if (buckets.values().stream().anyMatch(b->!b.matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]"))
                    || new java.util.HashSet<>(buckets.values()).size()!=buckets.size()
                    || (migrationEnabled || multipartEnabled) && !enabled) throw new IllegalArgumentException("受管空间配置不完整");
            aliases=aliases==null?java.util.Map.of():java.util.Map.copyOf(aliases);
            if (!aliases.keySet().containsAll(buckets.keySet()) || siteLimitBytes<1 || siteLimitBytes>FileCapacity.MAX_BYTES || aliases.keySet().stream()
                    .anyMatch(name->!name.matches("[a-z][a-z0-9_-]{0,63}") || "primary".equals(name)))
                throw new IllegalArgumentException("受管空间别名或上限无效");
        }
    }

    /** 已完成在线验证的资源服务身份。 */
    interface Identity { Actor current(); }

    @Bean Identity fileIdentity() {
        return () -> {
            try { return com.ingot.framework.file.FileActor.current(); }
            catch (SecurityException denied) { throw new FileFailure(401,"IdentityInvalid"); }
        };
    }

    @Bean Clock fileClock() { return Clock.systemUTC(); }

    @Bean S3Client privateStorage(Settings s) {
        return switch(s.driver()) {
            case "MINIO" -> new MinioService(s.endpoint(),s.accessKey(),s.secretKey(),s.region(),Duration.ofSeconds(2));
            case "RUSTFS" -> new RustfsService(s.endpoint(),s.accessKey(),s.secretKey(),s.region(),false);
            default -> throw new IllegalArgumentException("未登记的存储类型");
        };
    }
}
