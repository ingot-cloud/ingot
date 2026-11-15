package com.ingot.framework.security.account.domain.support;

import java.util.function.Supplier;
import com.ingot.framework.commons.model.security.*;
import com.ingot.framework.security.account.domain.port.outbound.AccountMutationPort;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * <p>保持非IAM账号域原有本地事务边界；不宣称具备跨库安全恢复能力。</p>
 * @author jy
 * @since 1.0.0
 */
public final class LocalAccountMutationPort implements AccountMutationPort {
    private final TransactionTemplate transactions;
    /** 使用账号域自身事务管理器。 */
    public LocalAccountMutationPort(PlatformTransactionManager manager) { transactions = new TransactionTemplate(manager); }
    /** 本地业务与已有提交后通知保持原语义。 */
    @Override public <T> T execute(Long id, UserTypeEnum userType, SecurityMutationType type, Supplier<T> action) {
        return transactions.execute(status -> action.get());
    }
}
