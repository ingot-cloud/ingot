package com.ingot.cloud.file;

import java.time.Duration;
import java.util.*;

import com.alibaba.csp.sentinel.*;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.flow.param.*;
import com.ingot.cloud.security.api.model.dto.BlacklistReportDTO;
import com.ingot.cloud.security.api.model.enums.BlacklistEventAction;
import com.ingot.cloud.security.api.model.enums.BlacklistTriggerSource;
import com.ingot.cloud.security.api.support.BlacklistReportEventMapper;
import com.ingot.framework.commons.constants.*;
import com.ingot.framework.commons.model.bff.FileSession;
import com.ingot.framework.gateway.rule.client.blacklist.BlacklistService;
import com.ingot.framework.gateway.rule.client.blacklist.model.IpKeyType;
import com.ingot.framework.gateway.rule.client.challenge.ChallengePolicyService;
import com.ingot.framework.gateway.rule.client.challenge.internal.ChallengeTypes;
import com.ingot.framework.gateway.rule.client.challenge.internal.PathMatcher;
import com.ingot.framework.gateway.rule.client.challenge.model.ChallengePolicy;
import com.ingot.framework.gateway.rule.client.ratelimit.RateLimitRuleService;
import com.ingot.framework.gateway.rule.client.ratelimit.model.*;
import com.ingot.framework.gateway.rule.client.violation.ViolationEscalationService;
import com.ingot.framework.security.core.context.SecurityAuthContext;
import com.ingot.framework.security.recording.transport.feign.SecurityEventReportPublisher;
import jakarta.servlet.http.*;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;

/** 复用安全中心规则、通行证、账号锁、临时封禁和事件通道。限流只按服务端解析的身份分桶。 */
@Component
@ConditionalOnProperty(name = "ingot.file.enabled", havingValue = "true")
@RequiredArgsConstructor
final class FilePoliciesAtEntry {
    private static final RedisScript<Long> CONSUME = RedisScript.of("""
            local v=redis.call('DECR',KEYS[1])
            if v<=0 then redis.call('DEL',KEYS[1]) end
            return v
            """, Long.class);
    private static final RedisScript<Long> VIOLATION = RedisScript.of("""
            local n=redis.call('INCR',KEYS[1])
            if n==1 then redis.call('EXPIRE',KEYS[1],ARGV[1]) end
            return n
            """, Long.class);
    private static final AntPathMatcher PATHS = new AntPathMatcher();
    private final StringRedisTemplate redis;
    private final BlacklistService lists;
    private final ChallengePolicyService challenges;
    private final RateLimitRuleService rates;
    private final ViolationEscalationService violations;
    private final org.springframework.beans.factory.ObjectProvider<SecurityEventReportPublisher> publisher;
    private volatile RateLimitSnapshot installed;

    boolean enforce(FileEntry.Context context, HttpServletRequest req, HttpServletResponse res) throws java.io.IOException {
        String ip = context.ip(), path = context.path().replaceFirst("^/api/", "/");
        var method = HttpMethod.valueOf(context.method());
        var user = context.published() ? null : SecurityAuthContext.getUser();
        String uid = user == null ? null : user.getId().toString();
        String client = user == null ? null : user.getClientId();
        String device = req.getHeader(HeaderConstants.BFF_DEVICE_FINGERPRINT_HEADER);
        String ua = req.getHeader("User-Agent"), ref = req.getHeader("Referer");
        if (user != null && present(RedisKeyConstants.AccountLock.uidKey(user.getUserType(),user.getId())))
            throw new FileFailure(403,"ACCOUNT_LOCKED");
        if (lists.isWhitelisted(ip,device,uid,client,ua,ref)) return true;
        if (blocked(IpKeyType.IP,ip) || blocked(IpKeyType.DEVICE,device) || blocked(IpKeyType.CLIENT,client)
                || lists.isBlocked(ip,device,uid,client,ua,ref)) throw new FileFailure(403,"FORBIDDEN_BLOCKED");
        boolean upload = HttpMethod.PUT.equals(method) && path.startsWith("/files/v1/uploads/");
        var rules = Objects.requireNonNull(upload ? challenges.uploadRules(path, FileEntry.CHECK)
                : challenges.fileRules(path, method));
        var snapshot = install();
        var always = rules.always();
        String scope = req.getHeader("In-Vc-Scope");
        String pass = req.getHeader("In-Vc-Pass-Token");
        var applicable = always == null ? rules.onLimit() : always;
        if (user != null && scope != null && pass != null && pass.matches("[0-9a-f]{32}")
                && applicable != null && scope.equals(applicable.getScope())) {
            Long remaining = redis.execute(CONSUME, List.of(RedisKeyConstants.Gateway.passTokenKey(scope, pass)));
            if (remaining == null) throw FileFailure.unavailable();
            if (remaining >= 0) return true;
        }
        if (always != null) return challenge(context, res, always);
        if (!limited(snapshot, path, ip, device, uid, client, upload)) return true;
        escalate(RedisKeyConstants.Gateway.RATE_LIMIT, ip, path, ua);
        var onLimit = rules.onLimit();
        if (onLimit != null) return challenge(context, res, onLimit);
        throw new FileFailure(429, "FileThrottled");
    }

    private boolean present(String key) {
        var answer = redis.hasKey(key);
        if (answer == null) throw FileFailure.unavailable();
        return answer;
    }

    private boolean blocked(IpKeyType type, String value) {
        return value != null && present(RedisKeyConstants.Gateway.tempBlockKey(type.dbCode(), value));
    }

    private boolean challenge(FileEntry.Context context, HttpServletResponse response, ChallengePolicy policy)
            throws java.io.IOException {
        if (context.published()) throw new FileFailure(403, "ActionDenied");
        var type = ChallengeTypes.toVcType(policy.getChallengeType());
        if (!"image".equals(type) || policy.getScope() == null || !policy.getScope().matches("[A-Za-z0-9_.:-]{1,128}"))
            throw FileFailure.unavailable();
        var payload = Map.of("vcType",type,"checkPath","/vc/image/check","scope",policy.getScope(),
                "scopeParam","In-Vc-Scope","passTokenParam","In-Vc-Pass-Token");
        response.setStatus(412);
        response.setHeader("Cache-Control","private, no-store");
        response.setHeader("X-FC-Error","CHALLENGE_REQUIRED");
        response.setHeader("X-FC-Challenge", "pre-execution");
        response.setContentType("application/json");
        response.getOutputStream().write(FileSession.encode(Map.of("code","CHALLENGE_REQUIRED",
                "message","请完成安全验证","data",payload)));
        return false;
    }

    /** 与 Gateway 的 Ant 分组一致，Sentinel 原规则不按方法缩小覆盖面。 */
    private RateLimitSnapshot install() {
        var snapshot = Objects.requireNonNull(rates.fileSnapshot());
        if (snapshot != installed) synchronized (this) {
            snapshot = Objects.requireNonNull(rates.fileSnapshot());
            if (snapshot != installed) {
                validate(snapshot);
                var rules = new ArrayList<ParamFlowRule>();
                for (var rule : snapshot.getRules()) if (rule.isEnabled()) {
                    var flow = new ParamFlowRule("file:" + rule.getCode()).setParamIdx(0).setCount(rule.getQps())
                            .setDurationInSec(Math.max(1,rule.getIntervalSec())).setBurstCount(rule.getBurst());
                    if (RateLimitControlBehavior.fromCode(rule.getControlBehavior()).isQueue())
                        flow.setControlBehavior(com.alibaba.csp.sentinel.slots.block.RuleConstant.CONTROL_BEHAVIOR_RATE_LIMITER);
                    rules.add(flow);
                }
                ParamFlowRuleManager.loadRules(rules);
                installed = snapshot;
            }
        }
        return snapshot;
    }

    static void validate(RateLimitSnapshot snapshot) {
        var groups = new HashMap<String, EndpointGroup>();
        for (var group : snapshot.getGroups()) {
            if (group.isEnabled() && (group.getCode() == null || group.getCode().isBlank()
                    || groups.put(group.getCode(), group) != null)) throw FileFailure.unavailable();
        }
        var codes = new HashSet<String>();
        for (var rule : snapshot.getRules()) {
            if (!rule.isEnabled()) continue;
            if (rule.getCode() == null || rule.getCode().isBlank() || !codes.add(rule.getCode())
                    || rule.getQps() <= 0 || rule.getBurst() < 0 || rule.getIntervalSec() < 0)
                throw FileFailure.unavailable();
            var patterns = rule.getPatternList();
            if (rule.getGroupCode() != null && !rule.getGroupCode().isBlank()) {
                var group = groups.get(rule.getGroupCode());
                if (group == null) throw FileFailure.unavailable();
                patterns = group.getPatternList();
            }
            if (patterns == null || patterns.isEmpty() || !patterns.stream().allMatch(PathMatcher::valid)
                    || PathMatcher.compile(patterns).size() != patterns.size()) throw FileFailure.unavailable();
        }
    }

    private boolean limited(RateLimitSnapshot snapshot, String path, String ip, String device, String uid,
                            String client, boolean upload) {
        for (var rule : snapshot.getRules()) {
            if (!rule.isEnabled()) continue;
            var patterns = rule.getPatternList();
            if (rule.getGroupCode() != null && !rule.getGroupCode().isBlank()) {
                var group = snapshot.getGroups().stream().filter(g -> g.isEnabled() && rule.getGroupCode().equals(g.getCode()))
                        .findFirst().orElse(null);
                if (group == null) throw FileFailure.unavailable();
                patterns = group.getPatternList();
            }
            if (patterns.stream().noneMatch(p -> PATHS.match(p.getPath().trim(),path)
                    || upload && PATHS.match(p.getPath().trim(), FileEntry.CHECK))) continue;
            var key = switch (Objects.requireNonNullElse(rule.getDimension(),RateLimitDimension.IP)) {
                case USER -> uid;
                case CLIENT -> client;
                case DEVICE -> device;
                default -> ip;
            };
            Object[] args = {Objects.requireNonNullElse(key, ip)};
            try {
                Entry entry = SphU.entry("file:" + rule.getCode(), EntryType.IN, 1, args);
                entry.exit(1, args);
            } catch (BlockException limited) { return true; }
        }
        if (installed != snapshot || rates.fileSnapshot() != snapshot) throw FileFailure.unavailable();
        return false;
    }

    private void escalate(String rule, String ip, String path, String ua) {
        var config = Objects.requireNonNull(violations.getConfig());
        if (!config.isEnabled()) return;
        String type = IpKeyType.IP.dbCode();
        long count = Objects.requireNonNull(redis.execute(VIOLATION,
                List.of(RedisKeyConstants.Gateway.violationKey(type,ip,rule)),Integer.toString(config.getWindowSec())));
        if (count < config.getBlockThreshold()) return;
        var ttl = Duration.ofSeconds(config.getTempBlockTtlSec());
        var key = RedisKeyConstants.Gateway.tempBlockKey(type,ip);
        if (!Objects.requireNonNull(redis.opsForValue().setIfAbsent(key,rule,ttl))) {
            redis.expire(key,ttl);
            return;
        }
        var dto = BlacklistReportDTO.builder().keyType(type).keyValue(ip).action(BlacklistEventAction.BLOCK.getCode())
                .triggerSource(BlacklistTriggerSource.AUTO.getCode()).ruleCode(rule).countInWindow(Math.toIntExact(count))
                .ttlSec(config.getTempBlockTtlSec()).realIp(ip).userAgent(ua).requestPath(path).build();
        var event = BlacklistReportEventMapper.toSecurityEvent(dto);
        event.setSourceModule("in-service-file");
        event.setSource("FILE");
        publisher.getObject().publish(event);
    }
}
