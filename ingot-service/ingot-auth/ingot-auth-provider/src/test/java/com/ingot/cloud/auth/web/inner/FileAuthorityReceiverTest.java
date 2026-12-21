package com.ingot.cloud.auth.web.inner;

import java.util.Map;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.security.file.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.web.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FileAuthorityReceiverTest {
    @Test void peerAndResourceIdentityMustAgreeBeforeTakingAnAuthoritySlot() throws Exception {
        var channels=mock(FileChannels.class);
        when(channels.controlPort()).thenReturn(5543);
        var plan=new FileIsolation.Budget(5,2,1,2,1);
        var peers=Map.of("file","a".repeat(64),"iam","b".repeat(64),"member","c".repeat(64));
        var beans=new DefaultListableBeanFactory();
        beans.registerSingleton("plan",new FileIsolation.Limits(plan,plan,plan,peers));
        var gate=new FileAdmission(2);
        beans.registerSingleton("gate",gate);
        var filter=FileSessionAPI.restrictFileListener(channels,beans.getBeanProvider(FileAdmission.class),
                beans.getBeanProvider(FileIsolation.Limits.class)).getFilter();
        for (String caller:java.util.List.of("file","iam","member","unregistered")) {
            String path=SessionAuthorityConstants.RESOLVE_ACCESS;
            var req=new MockHttpServletRequest("POST",path);
            req.setServletPath(path);
            req.setLocalPort(5543);
            req.setContent(new byte[]{1});
            req.addHeader(SessionAuthorityConstants.KEY_ID_HEADER,caller);
            var denied=new MockHttpServletResponse();
            filter.doFilter(req,denied,(a,b)->fail());
            assertEquals(403,denied.getStatus());
            if (peers.containsKey(caller)) {
                when(channels.trusted(req,5543,peers.get(caller))).thenReturn(true);
                filter.doFilter(req,new MockHttpServletResponse(),(a,b)->assertTrue(FileWork.active()));
                assertFalse(FileWork.active());
            }
        }
        assertEquals(3,gate.usage().accepted());
        assertEquals(0,gate.usage().active());
    }
}
