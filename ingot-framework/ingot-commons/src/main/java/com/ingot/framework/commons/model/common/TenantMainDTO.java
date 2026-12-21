package com.ingot.framework.commons.model.common;

import java.io.Serial;
import java.io.Serializable;

import lombok.Data;

/**
 * <p>Description  : AllowTenantDTO.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2023/7/26.</p>
 * <p>Time         : 4:35 PM.</p>
 */
@Data
public class TenantMainDTO implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L;
    /**
     * 租户ID
     */
    private String id;
    /**
     * 租户名称
     */
    private String name;
    /**
     * logo
     */
    private com.ingot.framework.commons.model.common.FileRef avatar;
    /**
     * 是否为主要租户
     */
    private Boolean main;
}
