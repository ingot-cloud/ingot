package com.ingot.cloud.member.web.v1.app;

import com.ingot.cloud.member.api.model.dto.user.MemberUserDTO;
import com.ingot.cloud.member.asset.MemberImageAccess;
import com.ingot.cloud.member.service.biz.BizAuthService;
import com.ingot.cloud.member.service.biz.BizUserService;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.commons.model.support.R;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import com.ingot.framework.commons.model.support.RShortcuts;
import com.ingot.framework.security.core.context.SecurityAuthContext;
import com.ingot.framework.security.crypto.annotation.InCryptoHybridContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * <p>Description  : AppUserAPI.</p>
 * <p>Author       : jy.</p>
 * <p>Date         : 2024/1/19.</p>
 * <p>Time         : 16:16.</p>
 */
@RestController
@Tag(description = "AppMemberUser", name = "App用户信息模块")
@RequestMapping("/v1/app/user")
@RequiredArgsConstructor
public class AppUserAPI implements RShortcuts {
    private final MemberImageAccess images;
    private final BizAuthService bizAuthService;
    private final BizUserService bizUserService;

    /** 关系撤销与权威服务不可用须区分，禁止返回内部调用详情。 */
    @ExceptionHandler(BizException.class)
    ResponseEntity<R<?>> accessFailure(BizException failure) {
        IamReasonCode reason;
        HttpStatus status;
        if (IamReasonCode.ACTION_DENIED.getCode().equals(failure.getCode())) {
            reason = IamReasonCode.ACTION_DENIED;
            status = HttpStatus.FORBIDDEN;
        } else if (IamReasonCode.AUTHORIZATION_UNAVAILABLE.getCode().equals(failure.getCode())) {
            reason = IamReasonCode.AUTHORIZATION_UNAVAILABLE;
            status = HttpStatus.SERVICE_UNAVAILABLE;
        } else {
            throw failure;
        }
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(R.error(reason));
    }

    @Operation(summary = "获取当前用户信息", description = "获取当前用户信息")
    @InCryptoHybridContext
    @GetMapping
    public R<?> user() {
        images.requireAppUser();
        return ok(bizAuthService.getUserInfo(SecurityAuthContext.getUser()));
    }

    @Operation(summary = "更新当前用户信息", description = "更新当前用户信息")
    @PutMapping
    public R<?> updateUser(@RequestBody MemberUserDTO params) {
        params.setId(images.requireAppUser());
        bizUserService.updateUser(params);
        return ok();
    }
}
