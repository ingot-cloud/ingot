package com.ingot.cloud.auth.ledger;

import com.ingot.framework.commons.utils.SecretPolicy;
import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.framework.commons.jackson.InJavaTimeModule;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;

/**
 * <p>持久签名密钥和轮换引用；缺失已引用密钥必须失败，不能另造密钥掩盖状态丢失。</p>
 * @author jy
 * @since 1.0.0
 */
public final class LedgerSigningKeys {
    static final String POINTER = "signingKeyId";
    private static final String NEXT = "preparedSigningKeyId";
    private static final String NEXT_SOURCE = "preparedForSigningKeyId";
    private static final int KEY_BITS = 2048;
    private static final int SCHEMA = 1;
    private static final int MAX_KEYS = 1000;
    private static final long USAGE_BUCKET_SECONDS = 3600;
    private final JdbcSecurityLedger ledger;
    private final Duration lifetime;
    private final Duration grace;
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new InJavaTimeModule());

    private final Duration prepareBefore;
    private final SigningKeyHints hints;

    /** 离线维护不启动后台任务，不依赖广播。 */
    public LedgerSigningKeys(JdbcSecurityLedger ledger, Duration lifetime, Duration grace) {
        this(ledger, lifetime, grace, Duration.ZERO, new SigningKeyHints("offline", null));
    }

    /** 签名期限从启用时起算，不能缩短已签令牌的验签寿命。 */
    public LedgerSigningKeys(JdbcSecurityLedger ledger, Duration lifetime, Duration grace,
                             Duration prepareBefore, SigningKeyHints hints) {
        if (lifetime.isNegative() || lifetime.isZero() || grace.isNegative() || prepareBefore.isNegative())
            throw new IllegalArgumentException("Invalid signing key duration");
        this.ledger = ledger;
        this.lifetime = lifetime;
        this.grace = grace;
        this.prepareBefore = prepareBefore;
        this.hints = hints;
    }

    /** 合并选钥与验签保留。签名计算在事务外执行，不跨请求保留私钥。 */
    public RSAKey forSigning(Instant tokenExpiresAt) {
        return select(tokenExpiresAt).key();
    }

    /** 单次编码持有的已解析密钥，复核时比对经认证的原始载荷，避免二次解析私钥。 */
    public final class Signing {
        private final LedgerEntry selected;
        private final RSAKey key;

        private Signing(LedgerEntry selected) {
            this.selected = selected;
            this.key = parse(selected);
        }

        /** 只供本次编码使用。 */
        public RSAKey key() { return key; }

        /** 交付前检查实际版本及吊销，允许正常轮换期间已保留的签名。 */
        public boolean available() {
            return ledger.signingTransaction(selected.id(), read -> {
                LedgerEntry row = read.candidate();
                if (row == null || !trusted(row) || !row.payload().equals(selected.payload())) return false;
                if (is(row, LedgerKeyStatus.SIGNING))
                    return row.id().equals(object(read.control().payload()).path(POINTER).asText(null));
                return is(row, LedgerKeyStatus.VERIFY) && retireAfter(row).isAfter(read.now());
            });
        }
    }

    /** 记录令牌实际验签期限后返回单次签名对象。 */
    public Signing select(Instant tokenExpiresAt) {
        java.util.Objects.requireNonNull(tokenExpiresAt);
        var selected = ledger.signingTransaction(hints.get(), read -> {
            var control = object(read.control().payload());
            String kid = control.path(POINTER).asText(null);
            LedgerEntry key = read.candidate();
            if (kid == null || key == null || !kid.equals(key.id())) {
                key = current(ledger, control, false);
            }
            if (key != null && !is(key, LedgerKeyStatus.SIGNING)) throw invalid();
            if (key != null && trusted(key) && key.expiresAt().isAfter(read.now())) {
                return new Selection(reserve(ledger, key, tokenExpiresAt), null);
            }
            String next = key != null && trusted(key) && !prepareBefore.isZero() ? control.path(NEXT).asText(null) : null;
            return new Selection(null, next);
        });
        LedgerEntry key = selected.key();
        if (key == null) key = switchKey(null, selected.prepared(), tokenExpiresAt);
        hints.remember(key.id());
        return new Signing(key);
    }

    private record Selection(LedgerEntry key, String prepared) {}

    private LedgerEntry reserve(JdbcSecurityLedger tx, LedgerEntry key, Instant expires) {
        if (expires == null) return key;
        Instant reserved = Instant.ofEpochSecond(Math.addExact(expires.getEpochSecond(), USAGE_BUCKET_SECONDS)
                / USAGE_BUCKET_SECONDS * USAGE_BUCKET_SECONDS).plus(grace);
        if (!reserved.isAfter(retireAfter(key))) return key;
        key = tx.read(LedgerTable.SIGNING_KEY, key.id(), true).orElseThrow(this::invalid);
        if (!trusted(key) || !is(key, LedgerKeyStatus.SIGNING)) throw invalid();
        if (!reserved.isAfter(retireAfter(key))) return key;
        var fields = new EnumMap<LedgerField, String>(LedgerField.class);
        fields.putAll(key.fields());
        fields.put(LedgerField.RETIRE_AFTER, reserved.toString());
        var updated = new LedgerEntry(key.id(), key.version() + 1, key.expiresAt(), key.payload(), fields);
        if (!tx.compareAndSet(LedgerTable.SIGNING_KEY, key.version(), updated)) throw invalid();
        return updated;
    }

    private Instant retireAfter(LedgerEntry key) {
        return Instant.parse(key.fields().get(LedgerField.RETIRE_AFTER));
    }

    private boolean is(LedgerEntry key, LedgerKeyStatus status) {
        return status.getValue().equals(key.fields().get(LedgerField.STATUS));
    }

    /** 仅在窗口内生成。密钥计算不持有控制锁，竞争失败的候选不会落库。 */
    public void prepare() {
        if (prepareBefore.isZero()) return;
        String source = ledger.transaction(tx -> due(tx, control(tx, false)));
        if (source == null) return;
        String kid = UUID.randomUUID().toString();
        String payload = generate(kid);
        ledger.transaction(tx -> {
            var control = control(tx, true);
            if (!source.equals(due(tx, control))) return null;
            if (!SecretPolicy.allows(SecretPolicy.JWT, kid)
                    || !tx.insert(LedgerTable.SIGNING_KEY, new LedgerEntry(kid, 0, null, payload,
                    Map.of(LedgerField.STATUS, LedgerKeyStatus.PREPARED.getValue())))) throw invalid();
            saveControl(tx, control, object(control.payload()).put(NEXT, kid).put(NEXT_SOURCE, source));
            return null;
        });
    }

    private String due(JdbcSecurityLedger tx, LedgerEntry row) {
        var control = object(row.payload());
        if (control.hasNonNull(NEXT)) return null;
        LedgerEntry key = current(tx, control, false);
        if (key == null || !trusted(key)) return null;
        var now = tx.now();
        return key.expiresAt().isAfter(now) && !key.expiresAt().isAfter(now.plus(prepareBefore)) ? key.id() : null;
    }

    /** 显式轮换与到期轮换锁定同一控制行，目标 kid 是幂等标识。 */
    public String rotate(String expected, String target) {
        if (expected == null || !SecretPolicy.signingSource(expected) || expected.equals(target)
                || !UUID.fromString(target).toString().equals(target)
                || !target.equals(SecretPolicy.active(SecretPolicy.JWT, target))) throw invalid();
        return switchKey(expected, target, null).id();
    }

    private LedgerEntry switchKey(String expected, String requested, Instant expires) {
        boolean manual = expected != null;
        boolean ready = requested != null && (!manual || ledger.transaction(tx ->
                requested.equals(object(control(tx, false).payload()).path(NEXT).asText(null))));
        String target = requested == null ? UUID.randomUUID().toString() : requested;
        String generated = ready ? null : generate(target);
        LedgerEntry result = ledger.transaction(tx -> {
            var row = control(tx, true);
            var control = object(row.payload());
            var existing = current(tx, control, true);
            Instant now = tx.now();
            if (manual) {
                if (!SecretPolicy.signingSource(expected) || !target.equals(SecretPolicy.active(SecretPolicy.JWT, target))
                        || existing == null || !trusted(existing)) throw invalid();
                if (existing.id().equals(target)) return existing;
                if (!existing.id().equals(expected)) throw invalid();
            } else if (existing != null && trusted(existing) && existing.expiresAt().isAfter(now)) {
                return reserve(tx, existing, expires);
            }
            var next = prepared(tx, control);
            if (ready && (next == null || !target.equals(next.id()) || !trusted(next)
                    || existing == null || !trusted(existing) || !existing.id().equals(control.path(NEXT_SOURCE).asText(null)))) {
                if (manual) throw invalid();
                return null;
            }
            if (!SecretPolicy.allows(SecretPolicy.JWT, target)) throw invalid();
            if (existing != null) changeStatus(tx, existing, trusted(existing) ? LedgerKeyStatus.VERIFY : LedgerKeyStatus.REVOKED);
            if (next != null && !ready) changeStatus(tx, next, LedgerKeyStatus.REVOKED);
            var active = new LedgerEntry(target, ready ? next.version() + 1 : 0, now.plus(lifetime),
                    ready ? next.payload() : generated, Map.of(LedgerField.STATUS, LedgerKeyStatus.SIGNING.getValue(),
                    LedgerField.RETIRE_AFTER, now.plus(lifetime).plus(grace).toString()));
            parse(active);
            boolean saved = ready ? tx.compareAndSet(LedgerTable.SIGNING_KEY, next.version(), active)
                    : tx.insert(LedgerTable.SIGNING_KEY, active);
            if (!saved) throw invalid();
            control.remove(NEXT);
            saveControl(tx, row, control.put(POINTER, target));
            // 紧急吊销先提交拒绝。立即补钥和中断后的首次签发都在激活事务内完成原工单。
            if (existing == null) JwtKeyJournal.completeReplacement(tx, target);
            return reserve(tx, active, expires);
        });
        // 预备版本在加锁前失效，重新生成。绝不延用过期私钥。
        return result != null ? result : switchKey(null, null, expires);
    }

    private LedgerEntry control(JdbcSecurityLedger tx, boolean lock) {
        return tx.read(LedgerTable.CONTROL, JdbcSecurityLedger.CONTROL_ID, lock).orElseThrow(this::invalid);
    }

    private LedgerEntry prepared(JdbcSecurityLedger tx, ObjectNode control) {
        if (!control.hasNonNull(NEXT)) return null;
        var key = tx.read(LedgerTable.SIGNING_KEY, control.get(NEXT).asText(), true).orElse(null);
        if (key != null && !is(key, LedgerKeyStatus.PREPARED)) throw invalid();
        return key;
    }

    private void saveControl(JdbcSecurityLedger tx, LedgerEntry control, ObjectNode payload) {
        if (!payload.hasNonNull(NEXT)) payload.remove(NEXT_SOURCE);
        if (!tx.compareAndSet(LedgerTable.CONTROL, control.version(),
                new LedgerEntry(control.id(), control.version() + 1, control.expiresAt(), encode(payload), control.fields())))
            throw invalid();
        hints.changed();
    }

    /** 吊销当前版本时连带废弃备用，先提交拒绝，再由独立事务生成替代版本。 */
    public void revoke(String id) {
        ledger.transaction(tx -> {
            if (SecretPolicy.managed() && SecretPolicy.allows(SecretPolicy.JWT, id)) throw invalid();
            var control = control(tx, true);
            var row = tx.read(LedgerTable.SIGNING_KEY, id, true).orElseThrow(this::invalid);
            if (is(row, LedgerKeyStatus.REVOKED)) return null;
            changeStatus(tx, row, LedgerKeyStatus.REVOKED);
            ObjectNode payload = object(control.payload());
            if (id.equals(payload.path(POINTER).asText())) {
                var next = prepared(tx, payload);
                if (next != null) changeStatus(tx, next, LedgerKeyStatus.REVOKED);
                payload.remove(POINTER);
                payload.remove(NEXT);
                saveControl(tx, control, payload);
            } else if (id.equals(payload.path(NEXT).asText())) {
                payload.remove(NEXT);
                saveControl(tx, control, payload);
            } else hints.changed();
            return null;
        });
    }
    /** 仅在已提交吊销后补齐签名版本，不为历史版本重复换钥。 */
    String ensureReplacement() {
        var active = ledger.transaction(tx -> current(tx, object(control(tx, false).payload()), false));
        if (active != null && trusted(active)) return active.id();
        return switchKey(null, null, null).id();
    }

    boolean matchesSourceOrTarget(String source, String target) {
        return ledger.transaction(tx -> {
            String active = object(control(tx, false).payload()).path(POINTER).asText(null);
            return source.equals(active) || target.equals(active);
        });
    }

    String plannedTarget(JdbcSecurityLedger tx) {
        var payload = object(control(tx, false).payload());
        var next = prepared(tx, payload);
        return next != null && payload.hasNonNull(POINTER) && payload.get(POINTER).equals(payload.get(NEXT_SOURCE))
                && trusted(next) ? next.id() : UUID.randomUUID().toString();
    }

    /** 在控制行已锁定时核对发起端看到的状态，避免把紧急换钥变成历史吊销。 */
    boolean isActive(JdbcSecurityLedger tx, String kid) {
        return kid.equals(object(control(tx, false).payload()).path(POINTER).asText(null));
    }

    private boolean trusted(LedgerEntry row) {
        return SecretPolicy.allows(SecretPolicy.JWT, row.id());
    }

    /** 公开端点只取得公钥，包含尚有已签 token 存活的历史密钥。 */
    public JWKSet publicKeys() {
        return ledger.transaction(tx -> {
            var result = new ArrayList<JWK>();
            Instant now = tx.now();
            for (LedgerKeyStatus status : new LedgerKeyStatus[]{LedgerKeyStatus.SIGNING, LedgerKeyStatus.VERIFY}) {
                for (LedgerEntry key : tx.find(LedgerTable.SIGNING_KEY, Map.of(LedgerField.STATUS, status.getValue()), MAX_KEYS, false)) {
                    if (!trusted(key)) continue;
                    if (status == LedgerKeyStatus.SIGNING || Instant.parse(key.fields().get(LedgerField.RETIRE_AFTER)).isAfter(now))
                        result.add(parse(key).toPublicJWK());
                }
            }
            return new JWKSet(result);
        });
    }

    /** 按JWT实际kid读取当前持久公钥；未知kid返回空，密文或存储故障继续失败。 */
    public JWKSet publicKeys(Set<String> keyIds) {
        if (keyIds == null || keyIds.isEmpty()) return publicKeys();
        if (keyIds.size() > MAX_KEYS || keyIds.stream().anyMatch(java.util.Objects::isNull)) throw invalid();
        return ledger.transaction(tx -> {
            var result = new ArrayList<JWK>();
            var keys = tx.readMany(LedgerTable.SIGNING_KEY, keyIds);
            // 仅 VERIFY 状态有退役截止时间。每次核验仍读取并认证当前账本行。
            Instant now = null;
            for (LedgerEntry key : keys.values()) {
                if (!trusted(key)) continue;
                String status = key.fields().get(LedgerField.STATUS);
                if (LedgerKeyStatus.SIGNING.getValue().equals(status)) {
                    result.add(parse(key).toPublicJWK());
                } else if (LedgerKeyStatus.VERIFY.getValue().equals(status)) {
                    if (now == null) now = tx.now();
                    if (Instant.parse(key.fields().get(LedgerField.RETIRE_AFTER)).isAfter(now))
                        result.add(parse(key).toPublicJWK());
                }
            }
            return new JWKSet(result);
        });
    }

    private LedgerEntry current(JdbcSecurityLedger tx, ObjectNode payload, boolean forUpdate) {
        if (!payload.hasNonNull(POINTER)) {
            if (!tx.find(LedgerTable.SIGNING_KEY, Map.of(LedgerField.STATUS, LedgerKeyStatus.SIGNING.getValue()), 1, false).isEmpty()) throw invalid();
            return null;
        }
        LedgerEntry key = tx.read(LedgerTable.SIGNING_KEY, payload.get(POINTER).asText(), forUpdate).orElseThrow(this::invalid);
        if (!LedgerKeyStatus.SIGNING.getValue().equals(key.fields().get(LedgerField.STATUS))) throw invalid();
        return key;
    }
    private void changeStatus(JdbcSecurityLedger tx, LedgerEntry key, LedgerKeyStatus status) {
        var fields = new EnumMap<LedgerField, String>(LedgerField.class); fields.putAll(key.fields()); fields.put(LedgerField.STATUS, status.getValue());
        if (!tx.compareAndSet(LedgerTable.SIGNING_KEY, key.version(),
                new LedgerEntry(key.id(), key.version() + 1, key.expiresAt(), key.payload(), fields))) throw invalid();
    }
    private String generate(String target) {
        try { return encode(new KeyDocument(SCHEMA, new RSAKeyGenerator(KEY_BITS).keyID(target).generate().toJSONString())); }
        catch (JOSEException exception) { throw invalid(); }
    }
    private RSAKey parse(LedgerEntry row) {
        try {
            KeyDocument doc = mapper.readValue(row.payload(), KeyDocument.class);
            if (doc.schemaVersion() != SCHEMA) throw invalid();
            RSAKey key = RSAKey.parse(doc.privateJwk());
            if (!row.id().equals(key.getKeyID()) || !key.isPrivate()) throw invalid();
            return key;
        } catch (JsonProcessingException | ParseException exception) { throw invalid(); }
    }
    private ObjectNode object(String json) {
        try { return mapper.readValue(json, ObjectNode.class); }
        catch (JsonProcessingException exception) { throw invalid(); }
    }
    private String encode(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException exception) { throw invalid(); }
    }
    private IllegalStateException invalid() { return new IllegalStateException("Security ledger signing key state is unavailable"); }

    /**
     * <p>带版本的私钥存储结构，只允许进入 AEAD 密文。</p>
     * @param schemaVersion 存储编码版本
     * @param privateJwk 完整私钥 JWK
     * @author jy
     * @since 1.0.0
     */
    private record KeyDocument(int schemaVersion, String privateJwk) {
        /** 不输出私钥。 */
        @Override public String toString() { return "LedgerKeyDocument[redacted]"; }
    }
}
