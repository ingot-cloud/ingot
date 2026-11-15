package com.ingot.cloud.auth.api.rpc;

import java.time.Instant;
import com.ingot.cloud.auth.api.model.dto.*;
import com.ingot.cloud.auth.api.model.vo.IssuedOrganizationSession;
import com.ingot.framework.commons.constants.ServiceNameConstants;
import com.ingot.framework.commons.model.bff.OrganizationPage;
import com.ingot.framework.commons.model.support.R;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.*;

/**
 * <p>组织切换专用的严格 token 验证与幂等签发执行面，仅供 BFF 内网调用。</p>
 * @author jy
 * @since 1.0.0
 */
@FeignClient(contextId = "organizationSessionService", value = ServiceNameConstants.AUTH_SERVICE,
        configuration = com.ingot.cloud.auth.api.config.OrganizationSessionFeignConfiguration.class)
public interface RemoteOrganizationSessionService {
    String ROOT = "/inner/organization-session";
    String VERIFY = ROOT + "/verify";
    String QUERY = ROOT + "/organizations/query";
    String TARGET = ROOT + "/target";
    String OPERATIONS = ROOT + "/operations";
    String OPERATION = OPERATIONS + "/{id}";
    String RESULT = OPERATION + "/result";

    /** 严格验证当前 JWT、在线 sid 和所有绑定标识，返回截断后的绝对截止。 */
    @PostMapping(VERIFY)
    R<Instant> verify(@RequestBody TenantSessionProof proof);

    /** 严格验 token 后读取其他有效组织；故障不得返回假空。 */
    @PostMapping(QUERY)
    R<OrganizationPage> query(@RequestBody TenantOrganizationRequest request);

    /** 创建事务前重验当前 token 和目标资格，不签发任何凭据。 */
    @PostMapping(TARGET)
    R<Instant> target(@RequestBody TenantSwitchIssueRequest request);

    /** 验 token 和目标成员后至多签发一次；重复调用只读取原结果。 */
    @PostMapping(OPERATION)
    R<IssuedOrganizationSession> issue(@PathVariable("id") String id, @RequestBody TenantSwitchIssueRequest request);

    /** 只查原签发结果，不重新执行签发；尚无完整结果时 data 为空。 */
    @PostMapping(RESULT)
    R<IssuedOrganizationSession> result(@PathVariable("id") String id, @RequestBody TenantSwitchIssueRequest request);
}
