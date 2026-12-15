package com.ingot.cloud.auth.config;

import java.time.Duration;
import com.ingot.cloud.auth.ledger.LedgerProperties;
import com.ingot.cloud.auth.ledger.SigningKeyHints;
import com.ingot.framework.eventbus.InvalidationBus;
import com.ingot.framework.eventbus.Subscription;
import com.ingot.framework.security.core.InSecurityProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 缺省无外部总线也可用，启用时才订阅并在关闭时解绑。 */
class SigningKeyHintsConfigurationTest {
    @Test void clusterIsOptIn() {
        var ledger = new LedgerProperties();
        ledger.setIncarnation("test-instance");
        var config = new SecurityLedgerConfiguration();
        var properties = new InSecurityProperties();
        var factory = new StaticListableBeanFactory();
        var provider = factory.getBeanProvider(InvalidationBus.class);
        assertEquals(Duration.ofDays(7), properties.getJwk().getPrepareBefore());
        assertFalse(properties.getJwk().isClusterEnabled());
        assertFalse(properties.getJwk().isRequireApproval());
        config.signingKeyHints(ledger, properties, provider).close();
        var bus = mock(InvalidationBus.class);
        var subscription = mock(Subscription.class);
        when(bus.subscribe(eq(SigningKeyHints.Changed.class), any())).thenReturn(subscription);
        factory.addBean("bus", bus);
        var environment = new MockEnvironment().withProperty("ingot.security.jwk.cluster-enabled", "true")
                .withProperty("ingot.security.jwk.require-approval", "true")
                .withProperty("ingot.security.jwk.prepare-before", "0s");
        properties = Binder.get(environment).bind("ingot.security", InSecurityProperties.class).get();
        assertTrue(properties.getJwk().isRequireApproval());
        assertEquals(Duration.ZERO, properties.getJwk().getPrepareBefore());
        config.signingKeyHints(ledger, properties, provider).close();
        verify(subscription).close();
    }
}
