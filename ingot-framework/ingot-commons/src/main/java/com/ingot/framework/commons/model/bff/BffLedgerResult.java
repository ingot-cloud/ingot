package com.ingot.framework.commons.model.bff;

import lombok.Data;
import lombok.ToString;

/**
 * <p>账本执行的内部结果，包含私有凭据的字段不得进入浏览器或日志。</p>
 * @author jy
 * @since 1.0.0
 */
@Data
@ToString(onlyExplicitlyIncluded = true)
public class BffLedgerResult {
    /** 当前绑定，缺失为null。 */
    private AuthBinding binding;
    /** 权威事务快照。 */
    private LoginTransaction transaction;
    /** 权威正式会话。 */
    private BffSession session;
    /** 仅 Gateway 读取 Cookie 时由 Auth 对同一实际 AT 验签并核验在线身份。 */
    private AuthorityIdentity relayIdentity;
    /** NX/确认等条件操作是否成功。 */
    private boolean accepted;
    /** TTL等非敏感计数。 */
    private long value;
    /** 注销是否仍对应当前绑定，过时退出不能清新Cookie。 */
    private boolean clearCookies;
}
