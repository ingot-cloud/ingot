package com.ingot.framework.security.account.domain.port.outbound;

import java.util.function.Supplier;
import com.ingot.framework.commons.model.security.*;

/**
 * <p>账号安全写事务边界。IAM实现持久跨库栅栏，其他账号域沿用本地事务契约。</p>
 * @author jy
 * @since 1.0.0
 */
public interface AccountMutationPort {
    /** 权限和凭据预检后执行；实现必须在业务写入前建立所需阻断，不能返回成功NoOp。 */
    <T> T execute(Long accountId, UserTypeEnum userType, SecurityMutationType type, Supplier<T> action);
}
