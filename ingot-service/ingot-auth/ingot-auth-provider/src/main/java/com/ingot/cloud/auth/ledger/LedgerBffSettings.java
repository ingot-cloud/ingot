package com.ingot.cloud.auth.ledger;

import java.util.Map;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;

/**
 * <p>Auth对BFF客户端、事务容量和期限的受信任配置快照，不从命令中接受策略。</p>
 * @param apps 服务端应用注册
 * @param maxActive 每绑定未终结事务上限
 * @param transactionSeconds 事务总期限
 * @param recoverySeconds 已完成结果的恢复窗口
 * @param sessionSeconds 初次登录配置期限
 * @author jy
 * @since 1.0.0
 */
public record LedgerBffSettings(Map<String, App> apps, int maxActive, long transactionSeconds,
        long recoverySeconds, long sessionSeconds) {
    /** 防御性复制应用注册及验证正数配置。 */
    public LedgerBffSettings {
        apps = Map.copyOf(apps);
        if (maxActive < 1 || transactionSeconds < 1 || recoverySeconds < 1 || sessionSeconds < 1)
            throw new IllegalArgumentException("Invalid BFF ledger limits");
    }

    /**
     * <p>应用固定的OAuth客户端和管理域。</p>
     * @param clientId 已注册客户端
     * @param domain 管理域
     * @author jy
     * @since 1.0.0
     */
    public record App(String clientId, AuthorizationDomain domain) { }
}
