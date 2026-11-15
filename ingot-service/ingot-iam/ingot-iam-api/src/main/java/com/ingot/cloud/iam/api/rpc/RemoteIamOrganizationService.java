package com.ingot.cloud.iam.api.rpc;

import com.ingot.cloud.iam.api.model.dto.user.*;
import com.ingot.framework.commons.constants.ServiceNameConstants;
import com.ingot.framework.commons.model.bff.OrganizationPage;
import com.ingot.framework.commons.model.support.R;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/**
 * <p>为 Auth 已验证的账号查询组织与目标成员，不能把客户端账号直接传入。</p>
 * @author jy
 * @since 1.0.0
 */
@FeignClient(contextId = "iamOrganizationService", value = ServiceNameConstants.IAM_SERVICE)
public interface RemoteIamOrganizationService {
    String ROOT = "/inner/organizations";
    String QUERY = ROOT + "/query";
    String IDENTITY = ROOT + "/identity";
    /** 会话激活时的两域成员解析，不提供平台组织切换。 */
    String SESSION_IDENTITY = ROOT + "/session-identity";
    /** 已完成结果恢复的账号安全门禁，不恢复业务资格。 */
    String RECOVERY_ACCOUNT = ROOT + "/recovery-account";

    /** 按账号与有效成员关系分页，不依赖原组织业务权限。 */
    @PostMapping(QUERY)
    R<OrganizationPage> query(@RequestBody OrganizationAccountQuery request);

    /** 重验账号、组织及成员状态，返回不带密码的单一身份。 */
    @PostMapping(IDENTITY)
    R<OrganizationIdentity> identity(@RequestBody OrganizationIdentityQuery request);

    /** 以Auth已验证候选解析当前成员；初次凭证登录保留强制改密入口。 */
    @PostMapping(SESSION_IDENTITY)
    R<OrganizationIdentity> sessionIdentity(@RequestBody SessionIdentityQuery request);
    /** 只读校验账号安全；旧凭据代次由Auth独立拒绝，不能仅凭本接口结果恢复身份。 */
    @PostMapping(RECOVERY_ACCOUNT)
    R<Boolean> recoveryAccount(@RequestBody RecoveryAccountQuery request);
}
