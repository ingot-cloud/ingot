package com.ingot.framework.commons.model.bff;

/**
 * <p>仅展示已认证账号可进入的组织标识及名称。</p>
 * @author jy
 * @since 1.0.0
 * @param id 组织 ID
 * @param name 组织名称
 */
public record OrganizationSummary(String id, String name) { }
