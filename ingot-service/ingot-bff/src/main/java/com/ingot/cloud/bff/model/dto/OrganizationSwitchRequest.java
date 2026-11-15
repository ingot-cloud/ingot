package com.ingot.cloud.bff.model.dto;

/**
 * <p>浏览器只选择目标组织，来源身份完全从正式会话取得。</p>
 * @author jy
 * @since 1.0.0
 * @param tenantId 目标租户 ID
 */
public record OrganizationSwitchRequest(String tenantId) { }
