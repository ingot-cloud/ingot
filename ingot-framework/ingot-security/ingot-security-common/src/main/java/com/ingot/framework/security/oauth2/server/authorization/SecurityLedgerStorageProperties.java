package com.ingot.framework.security.oauth2.server.authorization;

import com.ingot.framework.commons.model.security.LedgerStorageMode;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * <p>Auth与IAM共享的显式存储拓扑；只在账本消费者注册，不向其他服务强加账本依赖。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@Setter
@Validated
@ConfigurationProperties(SecurityLedgerStorageProperties.PREFIX)
public class SecurityLedgerStorageProperties {
    /** 共享部署配置前缀，其余Auth账本属性仍由Auth自身绑定。 */
    public static final String PREFIX = "ingot.security.ledger";
    /** Nacos中的唯一存储模式键。 */
    public static final String STORAGE_MODE_PROPERTY = PREFIX + ".storage-mode";
    /** 离线工具独立进程中的必填存储模式变量。 */
    public static final String STORAGE_MODE_ENV = "LEDGER_STORAGE_MODE";

    /** 无默认值；所有profile显式选择standalone或group-replication，启动绑定、重启生效。 */
    @NotNull(message = "Explicit security ledger storage mode is required")
    private LedgerStorageMode storageMode;

    /** 返回显式模式；手工构造时也不能将缺失值解释为单机。 */
    public LedgerStorageMode requiredMode() {
        if (storageMode == null) throw new IllegalStateException("Explicit security ledger storage mode is required");
        return storageMode;
    }
}
