package com.ingot.cloud.iam.interfaces.inner;

import com.ingot.cloud.iam.api.model.dto.user.*;
import com.ingot.cloud.iam.api.rpc.RemoteIamOrganizationService;
import com.ingot.cloud.iam.application.identity.OrganizationSwitchIdentityService;
import com.ingot.framework.commons.model.bff.OrganizationPage;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.commons.model.support.RShortcuts;
import com.ingot.framework.security.config.annotation.web.configuration.Permit;
import com.ingot.framework.security.config.annotation.web.configuration.PermitMode;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * <p>仅向 Auth 提供已认证账号的实时组织关系与目标成员，不对浏览器开放。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController
@Permit(mode = PermitMode.INNER)
@RequiredArgsConstructor
public class InnerOrganizationAPI implements RShortcuts {
    private final OrganizationSwitchIdentityService organizations;

    /** 查询已认证账号的其他有效组织。 */
    @PostMapping(RemoteIamOrganizationService.QUERY)
    public R<OrganizationPage> query(@RequestBody OrganizationAccountQuery request) {
        return ok(organizations.query(request));
    }

    /** 重新校验并解析目标成员，响应不包含密码。 */
    @PostMapping(RemoteIamOrganizationService.IDENTITY)
    public R<OrganizationIdentity> identity(@RequestBody OrganizationIdentityQuery request) {
        return ok(organizations.identity(request));
    }

    /** 在正式会话激活前检查两域成员，不向响应添加凭证。 */
    @PostMapping(RemoteIamOrganizationService.SESSION_IDENTITY)
    public R<OrganizationIdentity> sessionIdentity(@RequestBody SessionIdentityQuery request) {
        return ok(organizations.sessionIdentity(request));
    }
    /** Auth从原已完成结果解析账号后复验；不返回凭据或成员业务权限。 */
    @PostMapping(RemoteIamOrganizationService.RECOVERY_ACCOUNT)
    public R<Boolean> recoveryAccount(@RequestBody RecoveryAccountQuery request) {
        return ok(organizations.recoveryAccount(request));
    }
}
