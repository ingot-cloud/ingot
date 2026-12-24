package com.ingot.cloud.file;

import java.util.Map;

import com.ingot.cloud.file.api.FileManagement;
import com.ingot.cloud.file.api.FileProtocol.Actor;
import com.ingot.framework.audit.AuditMode;
import com.ingot.framework.commons.constants.BffConstants;
import com.ingot.framework.commons.constants.SecurityConstants;
import com.ingot.framework.commons.model.bff.FileSession;
import com.ingot.framework.file.FileActor;
import com.ingot.framework.security.core.context.SecurityAuthContext;
import com.ingot.framework.security.file.FileChannels;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * <p>BFF 只读文件审计。内部来源标记只限制路由，保留资源服务器的令牌、在线会话和账号校验。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name = {"ingot.file.enabled", "ingot.file.business.enabled", "ingot.file.management-enabled"},
        havingValue = "true")
@RequestMapping(headers = SecurityConstants.HEADER_FROM + "=" + SecurityConstants.HEADER_FROM_INSIDE_VALUE)
class InternalFileAuditController {
    private final FileChannels.Sites sites;
    private final FileConfiguration.Identity identity;
    private final ManagementGate gate;
    private final GovernanceQueries queries;
    private final FileData data;

    @GetMapping(FileManagement.AUDIT_CAPABILITY)
    ResponseEntity<?> capability() {
        gate.check(platformActor(), FileManagement.AUDIT);
        return FileController.ok(data.audit.mode());
    }

    @GetMapping(FileManagement.AUDIT_QUERY)
    ResponseEntity<?> page(@RequestParam Map<String, String> query, HttpServletResponse response) {
        var page = queries.audit(platformActor(), query);
        response.setHeader(AuditMode.RESPONSE_HEADER, data.audit.mode().name());
        return FileController.ok(page);
    }

    private Actor platformActor() {
        var user = SecurityAuthContext.getUser();
        if (user == null || !FileActor.until().isAfter(data.fileClock.instant()))
            throw new FileFailure(401, "IdentityInvalid");
        var actor = identity.current();
        var binding = user.getMetaValue("sessionBinding", FileSession.Binding.class);
        FileFailure.access(binding != null && BffConstants.APP_PLATFORM.equals(binding.appId())
                && "PLATFORM".equals(actor.domain()) && actor.tenant() == null
                && user.getId().toString().equals(actor.account())
                && sites.apps().stream().anyMatch(app -> binding.appId().equals(app.getAppId())
                        && app.getOauthClientId().equals(actor.app())));
        return actor;
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> error(Exception error, HttpServletResponse response) {
        return FileController.failure(error, response);
    }
}
