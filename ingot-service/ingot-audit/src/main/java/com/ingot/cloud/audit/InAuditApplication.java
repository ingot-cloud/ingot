package com.ingot.cloud.audit;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * <p>独立审计服务，只提供内网采集与按来源读取。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@EnableScheduling
@SpringBootApplication
public class InAuditApplication {
    /** 启动审计服务。 */
    public static void main(String[] args) {
        SpringApplication.run(InAuditApplication.class, args);
    }
}
