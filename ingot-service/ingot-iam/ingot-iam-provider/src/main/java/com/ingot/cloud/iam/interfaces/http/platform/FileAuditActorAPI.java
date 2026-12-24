package com.ingot.cloud.iam.interfaces.http.platform;

import java.util.List;
import java.util.Map;

import com.ingot.cloud.iam.application.audit.model.AuditReference;
import com.ingot.cloud.iam.application.diagnose.AuthorizationAuditService;
import com.ingot.framework.commons.constants.SecurityConstants;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.commons.model.support.RShortcuts;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * <p>仅供 BFF 读取已授权的文件审计页。内部标记不替代在线身份和成员读取权限。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@RestController
@RequiredArgsConstructor
public class FileAuditActorAPI implements RShortcuts {
    private final AuthorizationAuditService audits;

    /**
     * 批量读取平台成员引用。
     *
     * @param ids 当前页去重的成员编号
     * @return 按当前权限投影后的引用
     */
    @GetMapping(value = "/inner/iam/v1/platform/audits/file-actors",
            headers = SecurityConstants.HEADER_FROM + "=" + SecurityConstants.HEADER_FROM_INSIDE_VALUE)
    public R<Map<String, AuditReference>> actors(@RequestParam("ids") List<String> ids) {
        return ok(audits.fileActors(ids));
    }
}
