package com.ingot.cloud.iam.interfaces.http;

import com.ingot.cloud.iam.interfaces.http.platform.PlatformAccountAPI;
import com.ingot.cloud.iam.interfaces.http.platform.PlatformApplicationAPI;
import com.ingot.cloud.iam.interfaces.http.tenant.TenantSettingsAPI;
import com.ingot.cloud.iam.interfaces.inner.InnerLoginRecordAPI;
import com.ingot.cloud.iam.interfaces.inner.InnerOrganizationAPI;
import com.ingot.cloud.iam.interfaces.inner.InnerUserDetailsAPI;
import com.ingot.framework.commons.model.support.R;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * <p>账号安全变更依赖不确定时返回503，不以500或业务成功掩盖持久阻断状态。</p>
 * @author jy
 * @since 1.0.0
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = {CurrentSessionAPI.class, PlatformAccountAPI.class,
        PlatformApplicationAPI.class, TenantSettingsAPI.class, InnerLoginRecordAPI.class,
        InnerOrganizationAPI.class, InnerUserDetailsAPI.class})
public class SecurityMutationExceptionAdvice {
    /** 不返回底层SQL、地址、密码或会话标识。 */
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<R<Void>> unavailable() {
        return ResponseEntity.status(503).body(R.error(com.ingot.framework.commons.constants.SecurityMutationConstants.UNAVAILABLE_CODE, com.ingot.framework.commons.constants.SecurityMutationConstants.UNAVAILABLE_MESSAGE));
    }
}
