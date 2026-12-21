package com.ingot.framework.data.mybatis.scope.authorization;

import com.ingot.cloud.iam.api.model.dto.authorization.AuthorizationSnapshotDTO;
import com.ingot.cloud.iam.api.authorization.OnlineAuthorityConfiguration;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.cloud.iam.api.rpc.RemoteIamAuthorizationService;
import com.ingot.framework.cache.spi.RemoteUnavailableException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * <p>经 IAM 内部接口拉取授权快照；RPC 失败视为远端不可用，不得 fail-open。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@RequiredArgsConstructor
public class RemoteAuthorizationSnapshotLoader implements AuthorizationSnapshotLoader {

    private final RemoteIamAuthorizationService remoteIamAuthorizationService;

    @Override
    public AuthorizationSnapshotDTO load(long tenantId, long userId) {
        try {
            return OnlineAuthorityConfiguration.snapshot(remoteIamAuthorizationService, tenantId, userId);
        } catch (BizException ex) {
            if (IamReasonCode.IDENTITY_INVALID.getCode().equals(ex.getCode())) throw ex;
            throw new RemoteUnavailableException("authorization snapshot rpc failed", ex);
        } catch (RemoteUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("[AuthorizationSnapshot] remote load failed tenantId={} userId={}", tenantId, userId, ex);
            throw new RemoteUnavailableException("authorization snapshot rpc error", ex);
        }
    }
}
