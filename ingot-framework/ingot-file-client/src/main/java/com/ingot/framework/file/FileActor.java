package com.ingot.framework.file;

import java.util.Objects;

import com.ingot.cloud.file.api.FileProtocol.Actor;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.core.context.SecurityAuthContext;

/**
 * <p>File 与来源使用相同的在线身份键。</p>
 * @author jy
 * @since 1.0.0
 */
public final class FileActor {
    private FileActor() {}

    /** 只读取资源服务器已验签的 AT 与在线会话。未知时禁止签发文件许可。 */
    public static java.time.Instant until() {
        var auth = SecurityAuthContext.getAuthentication();
        if (!(auth instanceof com.ingot.framework.security.oauth2.server.resource.authentication.InJwtAuthenticationToken token)
                || !auth.isAuthenticated()) throw new SecurityException();
        var jwt = token.getToken().getExpiresAt();
        var session = SecurityAuthContext.getUser().getMetaValue("onlineSessionUntil", java.time.Instant.class);
        if (jwt == null || session == null) throw new SecurityException();
        return jwt.isBefore(session) ? jwt : session;
    }

    public static Actor current() {
        var user = SecurityAuthContext.getUser();
        if (user==null || user.getId()==null) throw new SecurityException();
        if (UserTypeEnum.APP.getValue().equals(user.getUserType())) {
            return new Actor("APP",Objects.toString(user.getTenantId(),null),user.getId().toString(),
                    user.getId().toString(),user.getUserType(),user.getClientId());
        }
        var context = user.getAuthorizationContext();
        if (context==null) throw new SecurityException();
        return new Actor(context.domain().name(),context.tenantId(),context.accountId(),context.memberId(),
                user.getUserType(),user.getClientId());
    }
}
