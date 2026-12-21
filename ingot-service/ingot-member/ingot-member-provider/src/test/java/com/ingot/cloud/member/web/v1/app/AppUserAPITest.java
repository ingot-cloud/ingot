package com.ingot.cloud.member.web.v1.app;

import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>本人资料端点区分无权与依赖不可用。</p>
 * @author jy
 * @since 1.0.0
 */
class AppUserAPITest {
    @Test
    void preservesAccessFailuresAndDoesNotReclassifyOtherErrors() {
        var api = new AppUserAPI(null, null, null);
        var denied = api.accessFailure(new BizException(IamReasonCode.ACTION_DENIED));
        assertEquals(403, denied.getStatusCode().value());
        assertEquals("ActionDenied", denied.getBody().getCode());
        assertEquals("no-store", denied.getHeaders().getCacheControl());
        var failure = api.accessFailure(new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE));
        assertEquals(503, failure.getStatusCode().value());
        assertEquals("AuthorizationUnavailable", failure.getBody().getCode());
        var invalid = new BizException(IamReasonCode.INVALID_ARGUMENT);
        assertSame(invalid, assertThrows(BizException.class, () -> api.accessFailure(invalid)));
    }
}
