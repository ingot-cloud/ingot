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
    private static final int KEY_BITS = 2048;
    private static final int SCHEMA = 1;
    private static final int MAX_KEYS = 1000;
    private static final long USAGE_BUCKET_SECONDS = 3600;
    private final JdbcSecurityLedger ledger;
    private final Duration lifetime;
    private final Duration grace;
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new InJavaTimeModule());

    /** 轮换与保留期使用既有配置；它们不能缩短已签 token 的实际验签寿命。 */
    public LedgerSigningKeys(JdbcSecurityLedger ledger, Duration lifetime, Duration grace) {
        if (lifetime.isNegative() || lifetime.isZero() || grace.isNegative()) throw new IllegalArgumentException("Invalid signing key duration");
        this.ledger = ledger;
        this.lifetime = lifetime;
        this.grace = grace;
    }

    /** 先持久保留到该 token 截止，再返回私钥；签名计算在事务之外完成。 */
    public RSAKey forSigning(Instant tokenExpiresAt) {
        LedgerEntry available = ledger.transaction(tx -> {
            LedgerEntry key = current(tx, false);
            return key != null && trusted(key) && key.expiresAt().isAfter(tx.now()) ? key : null;
        });
        if (available == null) available = switchKey(null, UUID.randomUUID().toString());
        final String keyId = available.id();
        return ledger.transaction(tx -> {
            LedgerEntry key = tx.read(LedgerTable.SIGNING_KEY, keyId, false).orElseThrow(this::invalid);
            if (!trusted(key) || !LedgerKeyStatus.SIGNING.getValue().equals(key.fields().get(LedgerField.STATUS))) throw invalid();
            // 保留上界按小时预留，避免每次签名更新同一密钥行。
            Instant reserved = Instant.ofEpochSecond(Math.addExact(tokenExpiresAt.getEpochSecond(), USAGE_BUCKET_SECONDS)
                    / USAGE_BUCKET_SECONDS * USAGE_BUCKET_SECONDS).plus(grace);
            Instant retained = Instant.parse(key.fields().get(LedgerField.RETIRE_AFTER));
            if (reserved.isAfter(retained)) {
                key = tx.read(LedgerTable.SIGNING_KEY, keyId, true).orElseThrow(this::invalid);
                if (!trusted(key) || !LedgerKeyStatus.SIGNING.getValue().equals(key.fields().get(LedgerField.STATUS))) throw invalid();
                retained = Instant.parse(key.fields().get(LedgerField.RETIRE_AFTER));
                var fields = new EnumMap<LedgerField, String>(LedgerField.class); fields.putAll(key.fields());
                fields.put(LedgerField.RETIRE_AFTER, reserved.isAfter(retained) ? reserved.toString() : retained.toString());
                if (!tx.compareAndSet(LedgerTable.SIGNING_KEY, key.version(),
                        new LedgerEntry(key.id(), key.version() + 1, key.expiresAt(), key.payload(), fields))) throw invalid();
            }
            return parse(key);
        });
    }

    /** 显式轮换与到期轮换锁定同一控制行。目标 kid 即本次操作的幂等标识。 */
    public String rotate(String expected, String target) {
        if (expected == null || !SecretPolicy.signingSource(expected) || expected.equals(target) || !UUID.fromString(target).toString().equals(target)
                || !target.equals(SecretPolicy.active(SecretPolicy.JWT, target))) throw invalid();
        return switchKey(expected, target).id();
    }

    private LedgerEntry switchKey(String expected, String target) {
        RSAKey candidate = generate(target);
        return ledger.transaction(tx -> {
            var control = tx.read(LedgerTable.CONTROL, JdbcSecurityLedger.CONTROL_ID, true).orElseThrow(this::invalid);
            var existing = current(tx, true);
            Instant now = tx.now();
            if (expected != null) {
                if (existing == null) throw invalid();
                if (existing.id().equals(target) && trusted(existing)) return existing;
                if (!existing.id().equals(expected)) throw invalid();
            } else if (existing != null && trusted(existing) && existing.expiresAt().isAfter(now)) return existing;
            if (existing != null) changeStatus(tx, existing, trusted(existing) ? LedgerKeyStatus.VERIFY : LedgerKeyStatus.REVOKED);
            if (!SecretPolicy.allows(SecretPolicy.JWT, target)) throw invalid();
            String kid = candidate.getKeyID();
            var inserted = new LedgerEntry(kid, 0, now.plus(lifetime),
                    encode(new KeyDocument(SCHEMA, candidate.toJSONString())),
                    Map.of(LedgerField.STATUS, LedgerKeyStatus.SIGNING.getValue(), LedgerField.RETIRE_AFTER, now.plus(lifetime).plus(grace).toString()));
            if (!tx.insert(LedgerTable.SIGNING_KEY, inserted)) throw invalid();
            ObjectNode payload = object(control.payload());
            payload.put(POINTER, kid);
            if (!tx.compareAndSet(LedgerTable.CONTROL, control.version(),
                    new LedgerEntry(control.id(), control.version() + 1, control.expiresAt(), encode(payload), control.fields()))) throw invalid();
            return inserted;
        });
    }

    /** 吊销历史或当前密钥。清除活动指针后由下一次签发创建新版本。 */
    public void revoke(String id) {
        if (SecretPolicy.managed() && SecretPolicy.allows(SecretPolicy.JWT, id)) throw invalid();
        ledger.transaction(tx -> {
            var control = tx.read(LedgerTable.CONTROL, JdbcSecurityLedger.CONTROL_ID, true).orElseThrow(this::invalid);
            var row = tx.read(LedgerTable.SIGNING_KEY, id, true).orElseThrow(this::invalid);
            if (LedgerKeyStatus.REVOKED.getValue().equals(row.fields().get(LedgerField.STATUS))) return null;
            changeStatus(tx, row, LedgerKeyStatus.REVOKED);
            ObjectNode payload = object(control.payload());
            if (id.equals(payload.path(POINTER).asText())) {
                payload.remove(POINTER);
                if (!tx.compareAndSet(LedgerTable.CONTROL, control.version(),
                        new LedgerEntry(control.id(), control.version() + 1, control.expiresAt(), encode(payload), control.fields()))) throw invalid();
            }
            return null;
        });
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
            Instant now = tx.now();
            for (LedgerEntry key : keys.values()) {
                if (!trusted(key)) continue;
                String status = key.fields().get(LedgerField.STATUS);
                if (LedgerKeyStatus.SIGNING.getValue().equals(status)
                        || (LedgerKeyStatus.VERIFY.getValue().equals(status)
                            && Instant.parse(key.fields().get(LedgerField.RETIRE_AFTER)).isAfter(now))) result.add(parse(key).toPublicJWK());
            }
            return new JWKSet(result);
        });
    }

    private LedgerEntry current(JdbcSecurityLedger tx, boolean forUpdate) {
        var control = tx.read(LedgerTable.CONTROL, JdbcSecurityLedger.CONTROL_ID, forUpdate).orElseThrow(this::invalid);
        ObjectNode payload = object(control.payload());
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
    private RSAKey generate(String target) {
        try { return new RSAKeyGenerator(KEY_BITS).keyID(target).generate(); }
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
