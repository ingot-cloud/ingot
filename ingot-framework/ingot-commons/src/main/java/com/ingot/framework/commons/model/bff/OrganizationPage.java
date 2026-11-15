package com.ingot.framework.commons.model.bff;

import java.util.List;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.ingot.framework.commons.model.iam.IamCountSerializer;

/**
 * <p>将当前组织与其他候选分开，未搜索的总数用于区分无候选和搜索空态。</p>
 * @author jy
 * @since 1.0.0
 * @param currentTenant 当前会话组织，名称可能不可取得
 * @param currentTenantAccessible 当前账号在原组织的成员资格是否仍有效
 * @param records 本页其他有效组织
 * @param total 搜索匹配的其他有效组织数量，JSON数字
 * @param switchableTotal 不受搜索影响的其他有效组织数量，JSON数字
 * @param page 页码
 * @param pageSize 每页数量
 */
public record OrganizationPage(OrganizationSummary currentTenant, boolean currentTenantAccessible,
        List<OrganizationSummary> records, @JsonSerialize(using = IamCountSerializer.class) long total,
        @JsonSerialize(using = IamCountSerializer.class) long switchableTotal, int page, int pageSize) { }
