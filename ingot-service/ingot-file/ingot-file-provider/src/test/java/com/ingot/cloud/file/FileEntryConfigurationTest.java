package com.ingot.cloud.file;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.handler.MappedInterceptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FileEntryConfigurationTest {
    private final DefaultListableBeanFactory beans = new DefaultListableBeanFactory();

    private FileEntryConfiguration configuration() {
        return new FileEntryConfiguration(beans.getBeanProvider(FilePoliciesAtEntry.class),
                beans.getBeanProvider(BusinessSources.class), Set.of(), "fc1-v1");
    }

    @Test
    void mvcCanRegisterBeforeFeignButMissingOrAmbiguousPolicyStopsStartup() {
        var config = configuration();
        config.addInterceptors(new InterceptorRegistry());
        assertThrows(NoSuchBeanDefinitionException.class, config::afterSingletonsInstantiated);
        beans.registerSingleton("one", mock(FilePoliciesAtEntry.class));
        beans.registerSingleton("two", mock(FilePoliciesAtEntry.class));
        assertThrows(NoUniqueBeanDefinitionException.class, config::afterSingletonsInstantiated);
    }

    @Test
    void publicReadsStillRequirePolicyAndFailClosedOnRemoteFailure() throws Exception {
        var config = configuration();
        var registry = new InterceptorRegistry() {
            MappedInterceptor first() { return (MappedInterceptor) getInterceptors().getFirst(); }
        };
        config.addInterceptors(registry);
        var policy = mock(FilePoliciesAtEntry.class);
        beans.registerSingleton("entryPolicy", policy);
        config.afterSingletonsInstantiated();

        var path = "/inner/file/v1/public/image";
        var context = new FileEntry.Context(path, "GET", "127.0.0.1", null, true);
        var request = new MockHttpServletRequest("GET", path);
        request.setAttribute(FileEntry.CONTEXT, context);
        var rejected = new MockHttpServletResponse();
        var allowed = new MockHttpServletResponse();
        when(policy.enforce(context, request, rejected)).thenThrow(new IllegalStateException());
        when(policy.enforce(context, request, allowed)).thenReturn(true);

        var interceptor = registry.first().getInterceptor();
        assertFalse(interceptor.preHandle(request, rejected, this));
        assertEquals(503, rejected.getStatus());
        assertEquals("AuthorizationUnavailable", rejected.getHeader("X-FC-Error"));
        assertTrue(interceptor.preHandle(request, allowed, this));
    }
}
