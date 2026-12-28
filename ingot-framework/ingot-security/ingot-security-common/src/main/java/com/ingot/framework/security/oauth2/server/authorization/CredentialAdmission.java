package com.ingot.framework.security.oauth2.server.authorization;

import java.util.Map;
import com.ingot.framework.security.core.userdetails.InUser;

/**
 * <p>在读取凭据前捕获撤销代次，验证凭据后重新确认；账号变更中的旧工作者不能签发身份。</p>
 * @author jy
 * @since 1.0.0
 */
public interface CredentialAdmission {
    /** 在重新加载权威凭据之前捕获账号安全代次。 */
    Map<String, Long> capture(InUser user);
    /** 密码校验成功后验证同一账号代次，并为当前服务端请求登记证明。 */
    void verified(InUser user, Map<String, Long> proof);

    /** 仅实际校验密码的授权走此入口。 */
    default void verifiedPassword(InUser user, Map<String, Long> proof) { verified(user, proof); }
}
