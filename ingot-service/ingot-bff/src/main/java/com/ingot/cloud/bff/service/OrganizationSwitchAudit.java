package com.ingot.cloud.bff.service;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import com.ingot.framework.commons.model.bff.LoginTransaction;
import com.ingot.cloud.security.api.model.enums.SecurityEventType;
import com.ingot.framework.security.account.domain.model.enums.EventSource;
import com.ingot.framework.security.recording.config.SecurityEventProperties;
import com.ingot.framework.security.recording.model.SecurityEventRecord;
import com.ingot.framework.security.recording.spi.SecurityEventPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * <p>在 BFF 会话真正提交后记录组织切换，不伪造密码登录成功事件。</p>
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrganizationSwitchAudit {
    private static final String SUCCESS = "SUCCESS";
    private static final String FAILURE = "FAILURE";
    private static final String SOURCE_TENANT = "sourceTenantId";
    private static final String TARGET_TENANT = "targetTenantId";
    private static final String TRANSACTION = "transactionId";
    private final ObjectProvider<SecurityEventPublisher> publishers;
    private final ObjectProvider<SecurityEventProperties> properties;

    /** 使用公开事务 ID 关联事件，不记录 token、sid、Cookie 或正式 sessionId。 */
    public void record(LoginTransaction tx, String sourceTenant, boolean success, String reason) {
        // 成功事实已由Auth与会话提交同事务登记，BFF重复恢复不能产生另一成功事件。
        if (success) return;
        var publisher = publishers.getIfAvailable();
        var settings = properties.getIfAvailable();
        if (publisher == null || settings == null) return;
        var type = SecurityEventType.TENANT_ORGANIZATION_SWITCH;
        try {
            publisher.publish(SecurityEventRecord.builder().eventId(UUID.randomUUID().toString().replace("-", ""))
                    .eventType(type.getCode()).eventCategory(type.getCategory().getCode()).occurredAt(Instant.now())
                    .userId(tx.getSourceUserId()).tenantId(Long.valueOf(tx.getTargetTenantId())).appId(tx.getAppId())
                    .result(success ? SUCCESS : FAILURE).reasonCode(reason).sourceModule(settings.getSourceModule())
                    .source(EventSource.AUTH.getValue()).extension(Map.of(SOURCE_TENANT, sourceTenant,
                            TARGET_TENANT, tx.getTargetTenantId(), TRANSACTION, tx.getTransactionId())).build());
        } catch (RuntimeException exception) {
            log.warn("[OrganizationSwitchAudit] publish unavailable, transaction={}", tx.getTransactionId());
        }
    }
}
