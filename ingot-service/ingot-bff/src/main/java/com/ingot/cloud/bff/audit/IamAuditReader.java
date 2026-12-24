package com.ingot.cloud.bff.audit;

import java.util.Map;

import com.ingot.framework.commons.constants.ServiceNameConstants;
import feign.Response;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.cloud.openfeign.SpringQueryMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * <p>转发网关核定的业务身份，由 IAM 按入口域重新授权。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@FeignClient(contextId = "iamAuditReader", name = ServiceNameConstants.IAM_SERVICE)
interface IamAuditReader {
    /** 只核验当前域入口。 */
    @GetMapping("/v1/{domain}/authorization/audits/capability")
    Response capability(@PathVariable("domain") String domain);

    /** 文件服务已授权的本页操作者，使用当前查看人的 IAM 权限批量解析。 */
    @GetMapping("/inner/iam/v1/platform/audits/file-actors")
    Response fileActors(@RequestParam("ids") String ids);

    /** 域参数仅由 BFF 的封闭映射产生。 */
    @GetMapping("/v1/{domain}/authorization/audits")
    Response page(@PathVariable("domain") String domain, @SpringQueryMap Map<String,String> query);
}
