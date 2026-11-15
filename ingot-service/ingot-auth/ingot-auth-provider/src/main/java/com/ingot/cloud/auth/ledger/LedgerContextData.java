package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import lombok.Data;
import lombok.ToString;

/**
 * <p>BFF当前登录上下文的绑定与交付事实，和sid/generation同事务推进。</p>
 * @author jy
 * @since 1.0.0
 */
@Data
@ToString(onlyExplicitlyIncluded = true)
public class LedgerContextData {
    /** 当前内部结构版本。 */
    public static final int SCHEMA = 1;
    /** 存储结构版本。 */
    private int schemaVersion = SCHEMA;
    /** 当前应用。 */
    private String appId;
    /** 原浏览器绑定摘要，不是认证凭据。 */
    private String bindingDigest;
    /** 当前绑定代次。 */
    private long bindingEpoch;
    /** 当前结果操作。 */
    private String operationId;
    /** 当前结果的实际Cookie恢复截止。 */
    private Instant recoveryExpiresAt;
    /** 首次实际Cookie请求确认时间；不能凭事务GET推测。 */
    private Instant deliveredAt;
}
