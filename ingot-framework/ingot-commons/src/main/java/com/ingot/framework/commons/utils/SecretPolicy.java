package com.ingot.framework.commons.utils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * <p>用可信部署固定的公钥、作用域和独立检查点验证策略。文件读取与验签在后台执行，业务调用逐次检查租期。</p>
 * @author jy
 * @since 1.0.0
 */
public final class SecretPolicy {
    /** JWT 签名与验签用途。 */
    public static final String JWT = "jwt";
    /** 传输密钥用途。 */
    public static final String TRANSPORT = "h2";
    /** 账本密文用途。 */
    public static final String LEDGER = "ledger";
    private static final String ALGORITHM = "Ed25519";
    private static final int MAX_SECONDS = 60;
    private static final int MAX_HEADER = 8192;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecretPolicy INSTANCE = create();
    private final Clock clock;
    private final PublicKey key;
    private final String scope;
    private final Path file;
    private final Path checkpoint;
    private volatile JsonNode current;
    private volatile long deadline;
    private long revision = -1;
    private long issued = -1;
    private JsonNode lastRules;
    private byte[] lastPolicy;
    private byte[] lastSeal;

    private static SecretPolicy create() {
        var env = System.getenv();
        if (env.keySet().stream().noneMatch(name -> name.startsWith("INGOT_TRUST_"))) return null;
        try {
            SecretPolicy reader = new SecretPolicy(env, Clock.systemUTC());
            reader.refresh();
            var executor = Executors.newSingleThreadScheduledExecutor(task -> {
                var thread = new Thread(task, "ingot-secret-policy");
                thread.setDaemon(true);
                return thread;
            });
            executor.scheduleWithFixedDelay(reader::refresh, 1, 1, TimeUnit.SECONDS);
            return reader;
        } catch (Exception invalid) {
            throw unavailable();
        }
    }

    SecretPolicy(Map<String, String> env, Clock clock) throws Exception {
        this.clock = clock;
        scope = env.get("INGOT_TRUST_SCOPE");
        file = Path.of(env.get("INGOT_TRUST_FILE"));
        checkpoint = Path.of(env.get("INGOT_TRUST_CHECKPOINT"));
        key = KeyFactory.getInstance(ALGORITHM).generatePublic(new X509EncodedKeySpec(
                Base64.getDecoder().decode(env.get("INGOT_TRUST_ANCHOR"))));
    }

    private JsonNode verified(byte[] bytes) throws Exception {
        JsonNode envelope = JSON.readTree(bytes);
        byte[] raw = envelope.required("payload").binaryValue();
        Signature verifier = Signature.getInstance(ALGORITHM);
        verifier.initVerify(key);
        verifier.update(raw);
        if (!verifier.verify(envelope.required("signature").binaryValue())) throw unavailable();
        JsonNode body = JSON.readTree(raw);
        if (!scope.equals(body.required("scope").textValue())) throw unavailable();
        return body;
    }

    synchronized void refresh() {
        try {
            byte[] seal = Files.readAllBytes(checkpoint);
            byte[] policy = Files.readAllBytes(file);
            if (java.util.Arrays.equals(lastPolicy, policy) && java.util.Arrays.equals(lastSeal, seal)) return;
            JsonNode pinned = verified(seal);
            JsonNode next = verified(policy);
            long version = next.required("revision").longValue();
            long start = next.required("issued").longValue();
            long end = next.required("expires").longValue();
            long now = seconds();
            if (version < revision || start < issued || start > now || now >= end || end - start != MAX_SECONDS
                    || version != pinned.required("revision").longValue()
                    || !next.required("state").equals(pinned.required("state"))
                    || !pinned.required("policy").asText().equals(java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(JSON.readTree(policy).required("payload").binaryValue())))
                    || (revision == version && !next.required("rules").equals(lastRules))) throw unavailable();
            revision = version;
            issued = start;
            lastRules = next.required("rules");
            lastPolicy = policy;
            lastSeal = seal;
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(end - now);
            current = next;
        } catch (Exception invalid) {
            current = null;
            lastSeal = null;
        }
    }

    private long seconds() { return clock.instant().getEpochSecond(); }

    private JsonNode rule(String purpose) {
        JsonNode snapshot = current;
        if (snapshot == null || seconds() < snapshot.path("issued").asLong()
                || seconds() >= snapshot.path("expires").asLong() || System.nanoTime() - deadline >= 0) throw unavailable();
        return snapshot.required("rules").required(purpose);
    }

    private static boolean listed(JsonNode list, String id) {
        for (JsonNode value : list) if (id.equals(value.textValue())) return true;
        return false;
    }

    boolean accepts(String purpose, String id) {
        JsonNode rule = rule(purpose);
        if (listed(rule.required("blocked"), id) || listed(rule.required("retired"), id)) return false;
        if (JWT.equals(purpose) || id.equals(rule.required("active").textValue())) return true;
        JsonNode until = rule.required("history").get(id);
        return until != null && (until.longValue() == 0 || seconds() < until.longValue());
    }

    /** 是否已接入站点策略。 */
    public static boolean managed() { return INSTANCE != null; }

    /** 对未接入的存量站点沿用既有版本选择。 */
    public static String active(String purpose, String original) {
        if (INSTANCE == null) return original;
        String id = INSTANCE.rule(purpose).required("active").textValue();
        if (!INSTANCE.accepts(purpose, id)) throw unavailable();
        return id;
    }

    /** 验签、解封及签发交付前检查实际使用的版本。 */
    public static boolean allows(String purpose, String id) {
        return id != null && !id.isBlank() && (INSTANCE == null || INSTANCE.accepts(purpose, id));
    }

    /** 策略受管时禁止跨环境装载业务材料。 */
    public static boolean matchesScope(String scope) {
        return !managed() || INSTANCE.scope.equals(scope);
    }

    /** 字段密钥只能使用签名策略登记的版本和套件组合。 */
    public static boolean permitsSuite(String purpose, String id, String suite) {
        if (!managed()) return true;
        synchronized (INSTANCE) {
            return INSTANCE.accepts(purpose, id)
                    && suite.equals(INSTANCE.rule(purpose).required("used").required(id).textValue());
        }
    }

    /** 网关仅用未验签的受保护头提前拒绝。成功仍须经 Auth 验签和在线态核对。 */
    public static boolean permittedHeader(String token) {
        if (!managed()) return true;
        try {
            int split = token.indexOf('.');
            if (split <= 0 || split > MAX_HEADER) return false;
            var header = JSON.readTree(Base64.getUrlDecoder().decode(token.substring(0, split)));
            return "RS256".equals(header.path("alg").textValue()) && allows(JWT, header.path("kid").textValue());
        } catch (java.io.IOException | IllegalArgumentException invalid) {
            return false;
        }
    }

    /** 当前活动清单不得回退到旧世代。 */
    public static boolean manifest(String id, long generation) {
        return INSTANCE == null || (id.equals(active(TRANSPORT, null))
                && generation >= INSTANCE.rule(TRANSPORT).path("generation").asLong());
    }

    /** 校验按新实例恢复或强制重置所需的双人授权。 */
    public static void requireRecovery(String operation, String target) {
        if (INSTANCE == null) return;
        INSTANCE.rule(LEDGER);
        for (JsonNode record : INSTANCE.current.required("maintenance")) {
            if (record.required("id").asText().equals(operation) && record.required("target").asText().equals(target)) return;
        }
        throw unavailable();
    }

    /** 只有新版本的受限换写进程可以解密已停止在线使用的历史密文。 */
    public static boolean migrationSource(String version) {
        if (INSTANCE == null) return false;
        var rule = INSTANCE.rule(LEDGER);
        return batchLimit() > 0 && rule.required("history").has(version)
                && !listed(rule.required("retired"), version) && !listed(rule.required("destroyed"), version);
    }

    /** 仅从已验签且租期仍有效的策略中读取平台工单。旧签发端没有此字段，仅允许离线执行。 */
    public static java.util.List<JwtApproval> jwtApprovals(String instance) {
        if (!managed()) return java.util.List.of();
        synchronized (INSTANCE) {
            INSTANCE.rule(JWT);
            var result = new java.util.ArrayList<JwtApproval>();
            for (JsonNode item : INSTANCE.current.path("jwtApprovals")) {
                if (!instance.equals(item.required("instance").asText()) || INSTANCE.seconds() >= item.required("expires").asLong())
                    continue;
                result.add(new JwtApproval(item.required("requestId").asText(), item.required("action").asText(),
                        item.required("kid").asText(), item.path("targetKid").asText(null)));
            }
            return java.util.List.copyOf(result);
        }
    }

    /** 已授权的 JWT 操作，吊销不指定替代版本。 */
    public record JwtApproval(String requestId, String action, String kid, String targetKid) {}

    /** 核对实际签名源版本，避免过期操作覆盖自动轮换。 */
    public static boolean signingSource(String id) {
        return INSTANCE == null || id.equals(INSTANCE.rule(JWT).required("previous").asText());
    }

    /** 维护入口只允许签名计划中的活动版本和批量上限。 */
    public static int batchLimit() {
        if (INSTANCE == null) throw unavailable();
        return INSTANCE.rule(LEDGER).required("limit").intValue();
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("Trusted secret policy unavailable");
    }
}
