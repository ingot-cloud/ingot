package com.ingot.cloud.auth.ledger;

import java.time.*;
import java.util.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ingot.framework.commons.model.bff.LoginTransaction;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * <p>Redis仅保留可删除的非敏感v2索引；任何身份放行均不读取本类输出。</p>
 * @author jy
 * @since 1.0.0
 */
public final class LedgerProjections {
    /** 密文任务与独立消费通道的固定前缀。 */
    public static final String OUTBOX_PREFIX = "projection:";
    /** 沿用v2命名空间，加入部署代号、公开上下文和结构版本。 */
    public static final String KEY_PREFIX = "in:bff:v2:";
    private static final int SCHEMA_VERSION = 1;
    private static final String ROOT_DIGEST = "derived-root";
    private static final String SID_DIGEST = "derived-sid";
    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final DefaultRedisScript<Long> APPLY = new DefaultRedisScript<>("""
            local old=redis.call('GET',KEYS[1])
            if old then
              local ok,value=pcall(cjson.decode,old)
              if ok and type(value.revision)=='string' then
                local previous=value.revision
                if #previous>#ARGV[1] or (#previous==#ARGV[1] and previous>ARGV[1]) then return 0 end
              end
            end
            redis.call('SET',KEYS[1],ARGV[2],'PXAT',ARGV[3])
            return 1
            """, Long.class);
    private final JdbcSecurityLedger ledger;
    private final LedgerAuthorizations authorizations;
    private final LedgerAuthorizationCodec codec;
    private final StringRedisTemplate redis;
    private final String incarnation;
    /** Redis故障只保留原任务重试，不进入用户认证事务。 */
    public LedgerProjections(JdbcSecurityLedger ledger, LedgerAuthorizations authorizations, LedgerAuthorizationCodec codec,
            StringRedisTemplate redis, String incarnation) {
        this.ledger = ledger; this.authorizations = authorizations; this.codec = codec; this.redis = redis; this.incarnation = incarnation;
    }
    /** 与身份变更同事务登记；原sid只存入受控AEAD载荷，不进入Redis或普通日志。 */
    public static void enqueue(JdbcSecurityLedger tx, String root, String sid) {
        var entry = new LedgerEntry(OUTBOX_PREFIX + UUID.randomUUID(), 0, null, OUTBOX_PREFIX + sid, Map.of(
                LedgerField.ROOT_ID, root, LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue(), LedgerField.ATTEMPTS, "0",
                LedgerField.LEASE_FENCE, "0", LedgerField.AVAILABLE_AT, tx.now().toString()));
        if (!tx.insert(LedgerTable.OUTBOX, entry)) throw new IllegalStateException("Projection task insertion conflict");
    }
    /** 重试始终重读当前账本；不得凭任务中的旧版本或Redis旧值恢复身份。 */
    public void deliver(String payload) {
        if (!payload.startsWith(OUTBOX_PREFIX)) throw new IllegalStateException("Invalid projection task");
        Projection value = snapshot(payload.substring(OUTBOX_PREFIX.length()));
        if (value == null) return;
        long ttl = Duration.between(Instant.now(), value.expiresAt()).toMillis();
        String key = key(value);
        if (ttl <= 0) { redis.delete(key); return; }
        try {
            Long applied = redis.execute(APPLY, List.of(key), value.revision(), MAPPER.writeValueAsString(value), Long.toString(value.expiresAt().toEpochMilli()));
            if (applied == null) throw new IllegalStateException("Projection write unconfirmed");
        } catch (java.io.IOException failure) { throw new IllegalStateException("Invalid projection encoding"); }
    }
    /** 仅内部测试/运维可读的非敏感快照，不代替AT和scope校验。 */
    public Projection snapshot(String sid) {
        return ledger.transaction(tx -> {
            var row = tx.read(LedgerTable.SESSION, sid, false).orElse(null);
            if (row == null) return null;
            var authorization = codec.decode(row.payload()).authorization();
            String operationId = authorization.getAttribute(LedgerAuthorizations.OPERATION);
            if (operationId == null) return null;
            var operation = tx.read(LedgerTable.OPERATION, operationId, false).orElse(null);
            if (operation == null) return null;
            var data = new LedgerOperationCodec().decode(operation.payload());
            String app = data.getCompletion() != null ? data.getCompletion().reference().appId()
                    : new LedgerBffCodec().decode(data.getTransactionJson(), LoginTransaction.class).getAppId();
            var root = tx.read(LedgerTable.CONTEXT, row.fields().get(LedgerField.ROOT_ID), false).orElse(null);
            if (root == null || row.expiresAt() == null || root.expiresAt() == null) return null;
            var state = LedgerLifecycle.getEnum(row.fields().get(LedgerField.STATUS));
            if (state == LedgerLifecycle.ACTIVE && authorizations.session(sid).isEmpty()) state = LedgerLifecycle.REVOKED;
            Instant cutoff = row.expiresAt().isBefore(root.expiresAt()) ? row.expiresAt() : root.expiresAt();
            return new Projection(SCHEMA_VERSION, incarnation, app, operationId,
                    tx.digest(ROOT_DIGEST, root.id()), tx.digest(SID_DIGEST, sid), Long.toString(row.version()),
                    Long.parseLong(row.fields().get(LedgerField.GENERATION)), state, cutoff);
        });
    }
    private String key(Projection value) {
        return KEY_PREFIX + "{" + value.appId() + "}:projection:" + value.incarnation() + ":" + value.contextVersion();
    }
    /**
     * <p>只含公开上下文、代次与HMAC索引，不含凭据、Cookie或正式sessionId。</p>
     * @param schemaVersion 投影结构版本
     * @param incarnation 持久部署代号
     * @param appId 固定应用
     * @param contextVersion 公开事务
     * @param rootDigest 不可逆root索引
     * @param sidDigest 不可逆sid索引
     * @param revision 字符串CAS版本，Redis Lua不使用浮点比较
     * @param generation 组织代次
     * @param state 派生状态，不能用于认证
     * @param expiresAt 原始硬截止
     * @author jy
     * @since 1.0.0
     */
    public record Projection(int schemaVersion, String incarnation, String appId, String contextVersion, String rootDigest,
            String sidDigest, String revision, long generation, LedgerLifecycle state, Instant expiresAt) { }
}
