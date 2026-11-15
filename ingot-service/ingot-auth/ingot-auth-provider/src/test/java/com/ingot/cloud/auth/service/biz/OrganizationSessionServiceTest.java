package com.ingot.cloud.auth.service.biz;

import java.time.Instant;
import com.ingot.cloud.auth.api.model.dto.*;
import com.ingot.cloud.auth.api.model.vo.IssuedOrganizationSession;
import com.ingot.cloud.auth.ledger.LedgerSwitchIssuance;
import com.ingot.cloud.iam.api.rpc.RemoteIamOrganizationService;
import com.ingot.framework.commons.error.BizException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * <p>公开服务委托持久幂等器；并发、重启、撤销与候选唯一性由真实MySQL集成测试验证。</p>
 * @author jy
 * @since 1.0.0
 */
class OrganizationSessionServiceTest {
    @Test void delegatesOnlyKnownOperationsToDurableAuthority() {
        var operations = mock(LedgerSwitchIssuance.class);
        var service = new OrganizationSessionService(mock(StrictOrganizationTokenVerifier.class), mock(RemoteIamOrganizationService.class), operations);
        String id = "operation-0123456789012345";
        var proof = new TenantSessionProof("server-token", "source", 1L, "42", "client", Instant.now().plusSeconds(600));
        var input = new TenantSwitchIssueRequest(proof, "43", "result-session-0123456789");
        var result = new IssuedOrganizationSession(input.resultSid(), "new-token", null, proof.notAfter());
        when(operations.issue(id, input)).thenReturn(result); when(operations.result(id, input)).thenReturn(result);
        assertSame(result, service.issue(id, input)); assertSame(result, service.result(id, input));
        assertThrows(BizException.class, () -> service.issue("invalid", input));
        verify(operations).issue(id, input); verify(operations).result(id, input); verifyNoMoreInteractions(operations);
    }
}
