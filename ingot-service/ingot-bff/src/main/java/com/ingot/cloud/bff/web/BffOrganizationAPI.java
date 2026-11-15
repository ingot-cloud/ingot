package com.ingot.cloud.bff.web;

import java.util.Map;
import com.ingot.cloud.bff.error.BffAuthException;
import com.ingot.cloud.bff.model.dto.*;
import com.ingot.cloud.bff.service.OrganizationSwitchService;
import com.ingot.framework.commons.constants.BffConstants;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.support.*;
import com.ingot.framework.security.config.annotation.web.configuration.Permit;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * <p>浏览器组织切换协议，由 BFF 校验正式 Cookie、CSRF、指纹并调用 Auth 严格验 token。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController
@Permit
@RequiredArgsConstructor
public class BffOrganizationAPI implements RShortcuts {
    private final OrganizationSwitchService organizations;

    /** 无副作用地查询当前账号的其他有效组织。 */
    @PostMapping(BffConstants.ORGANIZATIONS_QUERY)
    public R<OrganizationPage> query(@RequestBody OrganizationQuery query, HttpServletRequest request) {
        return ok(organizations.query(query, request));
    }
    /** 固定来源身份与目标组织，不签发凭据。 */
    @PostMapping(BffConstants.SWITCH_TRANSACTIONS)
    public R<OrganizationSwitchView> create(@RequestBody OrganizationSwitchRequest input, HttpServletRequest request) {
        return ok(organizations.create(input, request));
    }
    /** 再验当前 token 与目标资格后原子替换会话。 */
    @PostMapping(BffConstants.SWITCH_COMMIT)
    public R<OrganizationSwitchView> commit(@PathVariable("id") String id, @RequestBody Map<String, Object> body,
            HttpServletRequest request, HttpServletResponse response) {
        empty(body);
        return ok(organizations.commit(id, request, response));
    }
    /** 只读原绑定的切换阶段。 */
    @GetMapping(BffConstants.SWITCH_TRANSACTION)
    public R<OrganizationSwitchView> read(@PathVariable("id") String id, HttpServletRequest request) {
        return ok(organizations.read(id, request));
    }
    /** 恢复同一有效结果，不重新执行切换。 */
    @PostMapping(BffConstants.SWITCH_RESUME)
    public R<OrganizationSwitchView> resume(@PathVariable("id") String id, @RequestBody Map<String, Object> body,
            HttpServletRequest request, HttpServletResponse response) {
        empty(body);
        return ok(organizations.resume(id, request, response));
    }
    private void empty(Map<String, Object> body) {
        if (body == null || !body.isEmpty()) throw new BffAuthException(BffErrorCode.INVALID_REQUEST);
    }
}
