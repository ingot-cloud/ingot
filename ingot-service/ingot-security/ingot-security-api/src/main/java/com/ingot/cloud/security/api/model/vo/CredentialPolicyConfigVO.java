package com.ingot.cloud.security.api.model.vo;

import java.io.Serializable;
import java.util.Map;

import lombok.Data;

/**
 * CredentialPolicyConfigVO
 *
 * @author jy
 * @since 2026/1/30
 */
@Data
public class CredentialPolicyConfigVO implements Serializable {
    /**
     * ID
     */
    private Long id;

    /**
     * 策略类型与 CredentialPolicyType 一致，1 强度、2 历史、3 过期、4 初始密码。
     */
    private String policyType;

    /**
     * 策略配置JSON
     */
    private Map<String, Object> policyConfig;

    /**
     * 优先级，数字越小优先级越高
     */
    private Integer priority;

    /**
     * 是否启用
     */
    private Boolean enabled;

}
