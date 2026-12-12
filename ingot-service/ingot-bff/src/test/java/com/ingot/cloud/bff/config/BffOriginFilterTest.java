package com.ingot.cloud.bff.config;

import com.ingot.framework.commons.constants.BffConstants;
import com.ingot.framework.security.crypto.h2.RequestContext;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 来源过滤器在解密前看到的是 h2 媒体类型，不能把它当成非法正文拒绝。
 */
class BffOriginFilterTest {

    @Test
    void cryptoPostReachesTheNextFilter() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletRequest request = post(RequestContext.CONTENT_TYPE);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        verify(chain).doFilter(request, response);
    }

    @Test
    void plainPostIsRejectedBeforeDecryption() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(post("text/plain"), response, chain);

        assertEquals(400, response.getStatus());
        assertTrue(response.getContentAsString().contains("BFF_INVALID_REQUEST"));
        org.mockito.Mockito.verifyNoInteractions(chain);
    }

    private static BffOriginFilter filter() {
        BffAppRegistry registry = mock(BffAppRegistry.class);
        when(registry.requireFromRequest(org.mockito.ArgumentMatchers.any())).thenReturn(null);
        return new BffOriginFilter(registry);
    }

    private static MockHttpServletRequest post(String contentType) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", BffConstants.ROOT + "/platform/login");
        request.setContentType(contentType);
        return request;
    }
}
