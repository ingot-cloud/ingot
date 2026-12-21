package com.ingot.framework.gateway.rule.client.challenge.internal;

import java.util.Collections;
import java.util.List;

import com.ingot.cloud.security.api.model.enums.ChallengeCaptchaType;
import com.ingot.cloud.security.api.model.vo.policy.ChallengePolicyVO;
import com.ingot.cloud.security.api.model.vo.policy.EndpointPatternVO;
import com.ingot.cloud.security.api.model.vo.policy.SecurityPolicySnapshotVO;
import com.ingot.framework.cache.derived.VersionedDerivedCache;
import com.ingot.framework.gateway.rule.client.challenge.ChallengePolicyService;
import com.ingot.framework.gateway.rule.client.challenge.model.ChallengePolicy;
import com.ingot.framework.gateway.rule.client.challenge.model.ChallengeSnapshot;
import com.ingot.framework.gateway.rule.client.challenge.model.ChallengeTrigger;
import com.ingot.framework.gateway.rule.client.internal.GroupPatternResolver;
import com.ingot.framework.gateway.rule.client.internal.RemoteSnapshotFetcher;
import com.ingot.framework.gateway.rule.client.internal.SnapshotAssembler;
import com.ingot.framework.gateway.rule.client.model.EndpointPattern;
import com.ingot.framework.gateway.rule.client.ratelimit.model.EndpointGroup;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpMethod;

/**
 * <p>挑战策略服务 — remote 模式实现。</p>
 *
 * <p>激活条件：{@code ingot.security.challenge.enabled=true} 且
 * {@code ingot.security.challenge.policy.mode=remote}。</p>
 *
 * <p>从四域共享快照读取 {@code challengePolicies} 与 {@code groups}，按版本缓存编译后的
 * {@link CompiledChallengePolicy}（含路径匹配器，不可序列化，只留进程内）。
 * 不支持的 trigger 类型跳过并打 warn。</p>
 *
 * @author jy
 * @since 2026/5/26
 * @see VersionedDerivedCache
 */
@Slf4j
public class RemoteChallengePolicyService implements ChallengePolicyService {

    private final RemoteSnapshotFetcher fetcher;
    private final VersionedDerivedCache<SecurityPolicySnapshotVO, Compiled> cache;

    public RemoteChallengePolicyService(RemoteSnapshotFetcher fetcher) {
        this.fetcher = fetcher;
        this.cache = new VersionedDerivedCache<>(fetcher::versionOf, RemoteChallengePolicyService::compile);
    }

    /** 按路径 + 方法 + 触发类型匹配策略。 */
    @Override
    public FileRules uploadRules(String uploadPath, String preflightPath) {
        return strict().uploadRules(uploadPath, preflightPath);
    }

    @Override
    public ChallengePolicy match(String requestPath, HttpMethod method, ChallengeTrigger trigger) {
        return resolve().compiled.match(requestPath, method, trigger);
    }

    /** 按路径 + 方法 + scope 匹配；委托已编译索引。 */
    @Override
    public ChallengePolicy matchByScope(String requestPath, HttpMethod method, String scope) {
        return resolve().compiled.matchByScope(requestPath, method, scope);
    }

    /** 返回远端快照原始策略列表 + 版本号。 */
    @Override
    public ChallengeSnapshot getSnapshot() {
        return resolve().snapshot;
    }

    /** 清空共享快照与本域编译结果，下次 match 穿透到远端。 */
    @Override
    public void evictAll() {
        fetcher.evictAll();
        cache.evictAll();
        log.debug("[Challenge] remote policies evicted");
    }

    private Compiled resolve() {
        return cache.get(fetcher.fetch());
    }

    private static Compiled compile(SecurityPolicySnapshotVO vo) {
        List<ChallengePolicyVO> rawList = vo == null || vo.getChallengePolicies() == null
                ? Collections.emptyList() : vo.getChallengePolicies();
        List<ChallengePolicy> policies = rawList.stream()
                .map(RemoteChallengePolicyService::toPolicy)
                .filter(RemoteChallengePolicyService::isActivePolicy)
                .toList();
        List<EndpointGroup> groups = vo == null || vo.getGroups() == null
                ? GroupPatternResolver.emptyGroups()
                : vo.getGroups().stream().map(SnapshotAssembler::toGroup).toList();
        ChallengeSnapshot snap = new ChallengeSnapshot(policies, vo == null ? 0 : vo.getVersion());
        CompiledChallengePolicy c = CompiledChallengePolicy.compile(policies,
                GroupPatternResolver.fromGroups(groups));
        log.info("[Challenge] remote policies compiled, size={} version={}",
                c.all().size(), snap.getVersion());
        // 远端普通查询会跳过不支持的策略，预检不得把过滤后的空集当作无策略。
        boolean complete = vo != null && vo.getChallengePolicies() != null
                && rawList.stream().filter(ChallengePolicyVO::isEnabled).count() == policies.size()
                && rawList.stream().filter(ChallengePolicyVO::isEnabled).allMatch(v ->
                        ChallengeTrigger.VALUE_ALWAYS.equalsIgnoreCase(v.getTrigger())
                                || ChallengeTrigger.VALUE_ON_RATE_LIMIT.equalsIgnoreCase(v.getTrigger()));
        return new Compiled(snap, c, complete);
    }

    private static ChallengePolicy toPolicy(ChallengePolicyVO v) {
        try {
            return ChallengePolicy.builder()
                    .id(v.getId())
                    .code(v.getCode())
                    .groupCode(v.getGroupCode())
                    .patternList(v.getPatternList() == null ? List.of()
                            : v.getPatternList().stream().map(RemoteChallengePolicyService::toPattern).toList())
                    .trigger(ChallengeTrigger.parse(v.getTrigger()))
                    .challengeType(v.getChallengeType())
                    .passTokenTtlSec(orZero(v.getPassTokenTtlSec()))
                    .passTokenRemaining(orZero(v.getPassTokenRemaining()))
                    .scope(v.getScope())
                    .enabled(v.isEnabled())
                    .priority(v.getPriority())
                    .build();
        } catch (IllegalArgumentException ex) {
            log.warn("[Challenge] skip policy {} with unsupported trigger {}", v.getCode(), v.getTrigger());
            return null;
        }
    }

    private static boolean isActivePolicy(ChallengePolicy policy) {
        return policy != null && policy.isEnabled() && policy.getCode() != null
                && ChallengeCaptchaType.isSupported(policy.getChallengeType());
    }

    private static EndpointPattern toPattern(EndpointPatternVO v) {
        return EndpointPattern.of(v.getPath(), v.getMethod());
    }

    private static int orZero(Integer i) {
        return i == null ? 0 : i;
    }

    /** 缓存条目：原始快照 + 编译后的策略索引。 */
    private record Compiled(ChallengeSnapshot snapshot, CompiledChallengePolicy compiled, boolean complete) {
    }

    private CompiledChallengePolicy strict() {
        var current = cache.get(fetcher.fetchForFile());
        if (!current.complete) throw new IllegalStateException("Incomplete remote challenge snapshot");
        return current.compiled;
    }

    @Override
    public FileRules fileRules(String path, HttpMethod method) {
        return strict().fileRules(path, method);
    }
}
