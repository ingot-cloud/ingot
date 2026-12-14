package com.ingot.cloud.security.web.platform.security;

import java.time.DateTimeException;
import java.util.List;
import java.util.regex.Pattern;

import com.ingot.cloud.security.authorization.SecurityGlobalAccess;
import com.ingot.cloud.security.service.policy.HoneypotEventQueryService;
import com.ingot.cloud.security.service.policy.HoneypotEventQueryService.Page;
import com.ingot.framework.authorization.SdkAuthorizationException;
import com.ingot.framework.commons.jackson.ApiTime;
import com.ingot.framework.commons.model.iam.IamAction;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.security.access.HasAnyAuthority;
import com.ingot.framework.security.recording.model.CursorPageRequest;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * <p>平台访问防护的只读蜜罐记录，拒绝借用历史封禁权限。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@RestController
@RequiredArgsConstructor
public class HoneypotEventAPI {
    private static final int PAGE_SIZE = 20;
    private static final String CURSOR_TIME = "cursorReceivedAt";
    private static final String CURSOR_ID = "cursorId";
    private static final Pattern POSITIVE_LONG = Pattern.compile("[1-9][0-9]{0,18}");

    private final SecurityGlobalAccess access;
    private final HoneypotEventQueryService service;

    /** 仅接受成对且单值的时间与十进制正整数游标。 */
    @GetMapping("/platform/security/policy/honeypot-events")
    @HasAnyAuthority({IamAction.VALUE_PLATFORM_HONEYPOT_EVENT_READ})
    @Operation(summary = "分页查看最近 24 小时的网关蜜罐命中")
    public R<Page> list(@RequestParam MultiValueMap<String, String> params) {
        access.require(IamAction.PLATFORM_HONEYPOT_EVENT_READ);
        return R.ok(service.query(cursor(params)));
    }

    private static CursorPageRequest cursor(MultiValueMap<String, String> params) {
        var times = params.getOrDefault(CURSOR_TIME, List.of());
        var ids = params.getOrDefault(CURSOR_ID, List.of());
        if (times.isEmpty() && ids.isEmpty()) {
            return CursorPageRequest.firstPage(PAGE_SIZE);
        }
        if (times.size() != 1 || ids.size() != 1 || !POSITIVE_LONG.matcher(ids.getFirst()).matches()) {
            throw new SdkAuthorizationException(IamReasonCode.INVALID_ARGUMENT);
        }
        try {
            return new CursorPageRequest(PAGE_SIZE, ApiTime.parse(times.getFirst()), Long.parseLong(ids.getFirst()));
        } catch (DateTimeException | NumberFormatException e) {
            throw new SdkAuthorizationException(IamReasonCode.INVALID_ARGUMENT);
        }
    }
}
