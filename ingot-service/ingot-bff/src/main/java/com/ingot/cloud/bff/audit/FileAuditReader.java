package com.ingot.cloud.bff.audit;

import java.util.Map;

import com.ingot.cloud.file.api.FileManagement;
import feign.Response;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.cloud.openfeign.SpringQueryMap;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * <p>文件操作与文件详情共用的授权查询入口。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@FeignClient(contextId = "fileAuditReader", name = "in-service-file")
interface FileAuditReader {
    /** 核验文件审计权限。 */
    @GetMapping(FileManagement.AUDIT_CAPABILITY)
    Response capability();

    /** 文件、租户、来源权限和明细范围均由文件服务判断。 */
    @GetMapping(FileManagement.AUDIT_QUERY)
    Response page(@SpringQueryMap Map<String,String> query);
}
