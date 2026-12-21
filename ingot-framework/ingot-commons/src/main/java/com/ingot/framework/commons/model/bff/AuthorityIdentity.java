package com.ingot.framework.commons.model.bff;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import com.ingot.framework.commons.model.iam.AuthorizationContext;

/**
 * <p>内部认证结果只含实际获准身份，不能包含token或Cookie；浏览器接口不得复用。</p>
 * @param sid 权威会话标识
 * @param userId 账号
 * @param tenantId 租户
 * @param clientId OAuth客户端
 * @param username 账号名
 * @param authType 登录类型
 * @param userType 账号类型
 * @param context 成员及管理域
 * @param authorities 当前成员权限
 * @param deptIds 当前成员部门
 * @param issuedAt 原会话创建时间
 * @param expiresAt 凭据链绝对截止
 * @author jy
 * @since 1.0.0
 */
public record AuthorityIdentity(String sid, Long userId, Long tenantId, String clientId, String username,
        String authType, String userType, AuthorizationContext context, Set<String> authorities,
        List<Long> deptIds, Instant issuedAt, Instant expiresAt, FileSession.Binding sessionBinding) {
    public AuthorityIdentity(String sid, Long userId, Long tenantId, String clientId, String username,
            String authType, String userType, AuthorizationContext context, Set<String> authorities,
            List<Long> deptIds, Instant issuedAt, Instant expiresAt) {
        this(sid, userId, tenantId, clientId, username, authType, userType, context, authorities,
                deptIds, issuedAt, expiresAt, null);
    }
    /** 结果集合不可变。 */
    public AuthorityIdentity { authorities = authorities == null ? Set.of() : Set.copyOf(authorities); deptIds = deptIds == null ? List.of() : List.copyOf(deptIds); }
    /** 不在普通日志暴露内部会话标识和账号资料。 */
    @Override public String toString() { return "AuthorityIdentity[redacted]"; }
}
