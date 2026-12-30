package com.ingot.cloud.auth.ledger;

import java.util.Map;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * <p>持久安全账本的外置配置；密钥和实例代号不得使用节点随机默认值。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@Setter
@ToString(onlyExplicitlyIncluded = true)
@ConfigurationProperties(LedgerProperties.PREFIX)
public class LedgerProperties {
    /** 配置命名空间。 */
    public static final String PREFIX = "ingot.security.ledger";
    /** 启用提交后唤醒和有界补扫；缺省使用固定间隔，重启生效。 */
    private boolean adaptiveOutbox;
    /** 仅拦截过期配置，生产端已退出，存量任务仍可投递。 */
    public void setProjectionWritesEnabled(boolean enabled) {
        if (enabled) throw new IllegalArgumentException("Ledger projection writes have been retired");
    }
    /** 使用通道索引与 SKIP LOCKED 领取；须先部署 003、004，缺省关闭，重启生效。 */
    private boolean clusterOutbox;
    /** 共同持久部署代号，灾备恢复后必须更换。 */
    private String incarnation;
    /** 当前AEAD密钥版本。 */
    private String currentKeyId;
    /** 当前和历史AEAD密钥，Base64编码256位，禁止日志输出。 */
    private Map<String, String> encryptionKeys = Map.of();
    /** 独立索引HMAC密钥，Base64编码256位。 */
    private String indexKey;
    /** BFF应用的固定客户端及管理域。 */
    private Map<String, LedgerBffSettings.App> apps = Map.of();
    /** 每绑定未终结事务上限。 */
    private int maxActiveTransactions = 5;
    /** 事务期限秒数。 */
    private long transactionSeconds = 600;
    /** 已完成结果恢复窗口秒数。 */
    private long recoverySeconds = 60;
    /** 仅允许已完成全节点双读升级的应用写入新完成态，默认空集。 */
    private java.util.Set<String> compactBffApps = java.util.Set.of();
    /** 全节点可读后先启用擦除任务，再允许新操作使用 v2。 */
    private boolean recoveryErasureEnabled;
    /** 原始BFF登录绝对期限秒数。 */
    private long sessionSeconds = 7200;
    /** 兼容隔离验收开关；仅测试profile可启用，仍须显式storage-mode=standalone，不能覆盖拓扑。 */
    private boolean isolatedStandaloneTest;
    /** 仅隔离验收profile允许初始化全空、已迁移的账本。 */
    private boolean initializeEmptyTestLedger;
}
