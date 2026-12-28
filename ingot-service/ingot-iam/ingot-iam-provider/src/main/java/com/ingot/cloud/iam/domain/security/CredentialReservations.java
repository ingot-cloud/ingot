package com.ingot.cloud.iam.domain.security;

import com.ingot.framework.commons.model.security.CredentialGrace;

/**
 * <p>IAM 对已认证的 Auth 操作串行预占或确认。</p>
 * @author jy
 * @since 1.0.0
 */
public interface CredentialReservations {
    CredentialGrace.Reply reserve(CredentialGrace.Request request);
    CredentialGrace.Reply resolve(CredentialGrace.Resolution resolution);
}
