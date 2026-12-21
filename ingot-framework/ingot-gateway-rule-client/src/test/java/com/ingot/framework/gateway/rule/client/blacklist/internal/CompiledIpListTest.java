package com.ingot.framework.gateway.rule.client.blacklist.internal;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import com.ingot.framework.gateway.rule.client.blacklist.config.BlacklistProperties;
import com.ingot.framework.gateway.rule.client.blacklist.model.IpKeyType;
import com.ingot.framework.gateway.rule.client.blacklist.model.IpListItem;
import com.ingot.framework.gateway.rule.client.blacklist.model.IpListType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 名单热索引不会冻结生效时刻。 */
class CompiledIpListTest {
    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 19, 1, 0);

    private static IpListItem item(IpListType list, IpKeyType type, String value) {
        return IpListItem.builder().listType(list).keyType(type).keyValue(value).enabled(true)
                .effectiveAt(START).expiresAt(START.plusSeconds(1)).build();
    }

    @Test
    void allDimensionsUseHalfOpenWindowsWithoutEviction() {
        Clock clock = mock(Clock.class);
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        var another = item(IpListType.WHITE, IpKeyType.USER, "user");
        another.setEffectiveAt(START.plusSeconds(2));
        another.setExpiresAt(null);
        var index = CompiledIpList.compile(List.of(another,
                item(IpListType.WHITE, IpKeyType.USER, "user"),
                item(IpListType.BLACK, IpKeyType.USER_AGENT, "^bot"),
                item(IpListType.BLACK, IpKeyType.REFERER, "test"),
                item(IpListType.WHITE, IpKeyType.CIDR, "2001:db8::/32")), clock);
        for (int offset : new int[]{-1, 0, 1, 2}) {
            when(clock.instant()).thenReturn(START.plusSeconds(offset).toInstant(ZoneOffset.UTC));
            assertThat(index.contains(IpKeyType.USER, "user", false)).isEqualTo(offset == 0 || offset == 2);
            assertThat(index.isWhitelisted("2001:db8::1", null, null, null, null, null)).isEqualTo(offset == 0);
            assertThat(index.isBlocked(null, null, null, null, "bot1", null)).isEqualTo(offset == 0);
            assertThat(index.isBlocked(null, null, null, null, null, "test")).isEqualTo(offset == 0);
        }
    }

    @Test
    void invalidEnabledItemsNeverYieldPartialWhitelist() {
        var properties = new BlacklistProperties();
        var local = new LocalBlacklistService(properties);
        for (var invalid : List.of(item(IpListType.BLACK, IpKeyType.REFERER, "["),
                item(IpListType.BLACK, IpKeyType.CIDR, "127.0.0.1/33"))) {
            properties.getPolicy().setItems(List.of(item(IpListType.WHITE, IpKeyType.USER, "u"), invalid));
            assertThatThrownBy(() -> local.contains(IpKeyType.USER, "u", false)).isInstanceOf(RuntimeException.class);
            invalid.setEnabled(false);
            assertThat(local.contains(IpKeyType.USER, "other", false)).isFalse();
            local.evictAll();
        }
    }
}
