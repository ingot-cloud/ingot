package com.ingot.framework.gateway.rule.client.internal;

import java.util.List;
import com.ingot.cloud.security.api.model.vo.policy.*;
import com.ingot.framework.cache.source.CacheSource;
import com.ingot.framework.cache.source.CacheSourceHolder;
import com.ingot.framework.cache.spi.LayeredCache;
import com.ingot.framework.gateway.rule.client.challenge.internal.RemoteChallengePolicyService;
import com.ingot.framework.gateway.rule.client.ratelimit.internal.RemoteRateLimitRuleService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FileSnapshotTest {
    @Test
    @SuppressWarnings("unchecked")
    void unavailableOrPartialSnapshotCannotBecomeAnEmptyPolicy() {
        LayeredCache<String, SecurityPolicySnapshotVO> cache = mock(LayeredCache.class);
        var source = new CacheSourceHolder();
        var fetcher = new RemoteSnapshotFetcher(cache,source);
        var challenges = new RemoteChallengePolicyService(fetcher);
        var rates = new RemoteRateLimitRuleService(fetcher);
        var snapshot = new SecurityPolicySnapshotVO();
        when(cache.get(RemoteSnapshotFetcher.CACHE_KEY)).thenReturn(snapshot);
        String path = "/file/v1/thumbnails/batch";
        assertThrows(IllegalStateException.class, rates::fileSnapshot);
        assertThrows(IllegalStateException.class, () -> challenges.fileRules(path,HttpMethod.POST));
        snapshot.setVersion(1L);
        snapshot.setChallengePolicies(List.of());
        snapshot.setRateLimitRules(List.of());
        snapshot.setGroups(List.of());
        assertThrows(IllegalStateException.class, rates::fileSnapshot);
        snapshot.setIpList(List.of());
        assertNull(challenges.fileRules(path,HttpMethod.POST).always());
        assertTrue(rates.fileSnapshot().getRules().isEmpty());
        for (var fallback : List.of(CacheSource.LOCAL_FLOOR,CacheSource.LAST_KNOWN_GOOD)) {
            source.mark(fallback);
            assertThrows(IllegalStateException.class, rates::fileSnapshot);
            assertThrows(IllegalStateException.class, () -> challenges.fileRules(path,HttpMethod.POST));
            assertThrows(IllegalStateException.class, () -> challenges.uploadRules("/files/v1/uploads/id","/check"));
        }
        source.mark(CacheSource.REMOTE);
        var rule = new ChallengePolicyVO();
        rule.setCode("batch");
        rule.setEnabled(true);
        rule.setScope("batch");
        rule.setChallengeType("SLIDER");
        rule.setTrigger("always");
        rule.setGroupCode("missing");
        snapshot.setChallengePolicies(List.of(rule));
        snapshot.setVersion(2L);
        assertThrows(IllegalStateException.class, () -> challenges.fileRules(path,HttpMethod.POST));
        rule.setChallengeType("unknown");
        snapshot.setVersion(3L);
        assertThrows(IllegalStateException.class, () -> challenges.fileRules(path,HttpMethod.POST));
        snapshot.setChallengePolicies(List.of());
        snapshot.setVersion(4L);
        assertNull(challenges.fileRules(path,HttpMethod.POST).always());
    }
}
