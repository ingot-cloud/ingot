package com.ingot.cloud.file;

import com.ingot.framework.oss.minio.MinioAutoConfiguration;
import com.ingot.framework.oss.rustfs.RustfsAutoConfiguration;
import com.ingot.framework.security.config.annotation.web.configuration.EnableInWebSecurity;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * <p>文件服务使用在线资源服务身份链，独立选择受管存储驱动。</p>
 * @author jy
 * @since 1.0.0
 */
@EnableInWebSecurity
@EnableDiscoveryClient
@EnableScheduling
@SpringBootApplication(exclude = {MinioAutoConfiguration.class, RustfsAutoConfiguration.class})
public class InFileApplication {
    /** 启动文件服务。 */
    public static void main(String[] args) {
        SpringApplication.run(InFileApplication.class, args);
    }
}
