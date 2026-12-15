package com.ingot.cloud.auth.web;

import java.util.List;
import com.ingot.cloud.auth.ledger.JwtKeyOperations;
import com.ingot.cloud.auth.ledger.JwtKeyOperations.Command;
import com.ingot.cloud.auth.ledger.JwtKeyOperations.Inventory;
import com.ingot.cloud.auth.ledger.JwtKeyOperations.Operation;
import com.ingot.framework.authorization.AuthorizationAccess;
import com.ingot.framework.authorization.AuthorizationClient;
import com.ingot.framework.authorization.FieldPolicyProcessor;
import com.ingot.framework.authorization.SdkAuthorizationException;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.iam.IamAction;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.commons.model.iam.SecurityResources;
import com.ingot.framework.commons.model.iam.extension.AuthorizationRequest;
import com.ingot.framework.commons.model.iam.extension.ScopeTarget;
import com.ingot.framework.commons.model.support.R;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

/**
 * <p>安全中心的 JWT 元数据和变更入口。直接执行及独立签批均限平台全局范围。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController
@RequestMapping("/platform/jwt-keys")
@RequiredArgsConstructor
public class PlatformJwtKeyAPI {
    private final AuthorizationAccess access;
    private final AuthorizationClient client;
    private final JwtKeyOperations operations;

    /** 查询本账本的密钥及近期工单。 */
    @GetMapping
    public R<Inventory> inventory() {
        require(IamAction.PLATFORM_JWT_KEY_READ);
        return R.ok(operations.inventory());
    }

    /** 按客户端生成的操作号确认原结果。 */
    @GetMapping("/operations/{requestId}")
    public R<Operation> lookup(@PathVariable String requestId) {
        require(IamAction.PLATFORM_JWT_KEY_READ);
        return R.ok(operations.lookup(requestId));
    }

    /** 执行或申请普通轮换，旧版本保留验签。 */
    @PostMapping("/rotate")
    public R<Operation> rotate(@RequestBody Command command, HttpServletRequest request) {
        return submit(IamAction.PLATFORM_JWT_KEY_ROTATE, JwtKeyOperations.ROTATE, command, request);
    }

    /** 执行或申请紧急吊销，本站结果不代表全节点均已生效。 */
    @PostMapping("/revoke")
    public R<Operation> revoke(@RequestBody Command command, HttpServletRequest request) {
        return submit(IamAction.PLATFORM_JWT_KEY_REVOKE, JwtKeyOperations.REVOKE, command, request);
    }

    private R<Operation> submit(IamAction action, String name, Command command, HttpServletRequest request) {
        var actor = require(action);
        return R.ok(operations.submit(name, command, actor, request.getRemoteAddr()));
    }

    private AuthorizationContext require(IamAction action) {
        var key = SecurityResources.JWT_KEYS.key();
        // 写操作带上读取权限一起实时求值，避免复用撤权前的只读缓存。
        String read = IamAction.PLATFORM_JWT_KEY_READ.getCode();
        var codes = action == IamAction.PLATFORM_JWT_KEY_READ ? List.of(read) : List.of(read, action.getCode());
        var decision = client.evaluate(new AuthorizationRequest(key, codes));
        if (decision == null || decision.context() == null)
            throw new SdkAuthorizationException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
        if (!key.equals(decision.resource()) || decision.context().domain() != AuthorizationDomain.PLATFORM)
            throw new SdkAuthorizationException(IamReasonCode.ACTION_DENIED);
        var global = new ScopeTarget(null, null, null, List.of());
        for (var code : codes) {
            access.requireTarget(decision, code, global);
            FieldPolicyProcessor.forAction(decision, code);
        }
        return decision.context();
    }

    /** 屏蔽数据库和签名策略的内部异常。 */
    @ExceptionHandler({DataAccessException.class, IllegalStateException.class})
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public R<Void> unavailable() {
        return R.error("JwkUnavailable", "密钥管理暂时不可用，请核对原操作状态");
    }
}
