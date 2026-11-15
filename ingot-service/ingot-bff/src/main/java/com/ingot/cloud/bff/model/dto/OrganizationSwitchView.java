package com.ingot.cloud.bff.model.dto;

import java.time.Instant;
import com.ingot.framework.commons.model.bff.BffSwitchStage;

/**
 * <p>不包含凭据的公开切换阶段，是否建立结果以实际 Cookie 为准。</p>
 * @author jy
 * @since 1.0.0
 * @param transactionId 本次事务
 * @param tenantId 固定目标租户
 * @param stage 当前阶段
 * @param expiresAt 本次事务截止
 * @param recoveryExpiresAt 完成结果恢复截止
 * @param sessionEstablished 实际 Cookie 是否指向本次结果，仅完成时有值
 */
public record OrganizationSwitchView(String transactionId, String tenantId, BffSwitchStage stage,
        Instant expiresAt, Instant recoveryExpiresAt, Boolean sessionEstablished) { }
