package com.ingot.cloud.auth.event;

import java.util.concurrent.*;
import com.ingot.cloud.iam.api.rpc.RemoteIamLoginRecordService;
import com.ingot.cloud.member.api.rpc.RemoteMemberLoginRecordService;
import com.ingot.framework.commons.model.common.AuthFailureDTO;
import com.ingot.framework.commons.model.event.LoginFailureEvent;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.annotation.EnableAsync;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Auth 异步通知丢失回包不得重放原始失败。
 * @author jy
 * @since 1.0.0
 */
class LoginEventDeliveryTest {
    @EnableAsync
    static class AsyncConfiguration {}

    @Test void iamUnavailableRemainsAServiceFailure() {
        var iam = mock(com.ingot.cloud.iam.api.rpc.RemoteIamUserDetailsService.class);
        var remote = new com.ingot.cloud.auth.service.biz.impl.DefaultIamRemoteUserDetailsService(iam);
        String code = com.ingot.framework.commons.constants.SecurityMutationConstants.UNAVAILABLE_CODE;
        when(iam.getUserAuthDetails(any())).thenThrow(new com.ingot.framework.feign.exception.InFeignException(code, "internal"));
        var failure = assertThrows(org.springframework.security.oauth2.core.OAuth2AuthenticationException.class,
                () -> remote.fetchUserDetails(new com.ingot.framework.commons.model.security.UserDetailsRequest()));
        assertEquals(code, failure.getError().getErrorCode());
        assertFalse(failure.getError().getDescription().contains("internal"));
    }

    @Test void lostReplyDoesNotReplayOriginalFailure() throws Exception {
        var iam = mock(RemoteIamLoginRecordService.class);
        var member = mock(RemoteMemberLoginRecordService.class);
        var caller = Thread.currentThread();
        var worker = new CompletableFuture<Thread>();
        when(iam.record(any())).thenAnswer(invocation -> {
            worker.complete(Thread.currentThread());
            throw new IllegalStateException("response lost");
        });
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(AsyncConfiguration.class);
            context.registerBean(LoginEventListener.class, () -> new LoginEventListener(iam, member));
            context.refresh();
            var payload = new AuthFailureDTO();
            payload.setUserType(UserTypeEnum.ADMIN.getValue());
            payload.setTenantId("23");
            context.publishEvent(new LoginFailureEvent(payload));
            assertNotSame(caller, worker.get(5, TimeUnit.SECONDS));
        }
        verify(iam).record(argThat(dto -> !dto.isSuccess() && Long.valueOf(23L).equals(dto.getTenantId())));
        verifyNoMoreInteractions(iam, member);
    }
}
