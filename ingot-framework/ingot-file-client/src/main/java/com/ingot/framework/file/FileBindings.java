package com.ingot.framework.file;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.file.api.FileProtocol.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * <p>来源事务适配器。业务更新、消费凭证和写发件箱必须使用同一数据源。</p>
 * @author jy
 * @since 1.0.0
 */
public final class FileBindings {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;
    private final java.util.Map<String,BindingRule> rules;

    /** 转换仅允许在创建目标时按来源显式声明，固定归属默认不变。 */
    public interface Conversion {
        boolean allows(String initialOwner,String initialTenant,Key target,String owner);
    }

    /** 服务端登记的规范字段和凭证消费边界。 */
    public record BindingRule(String source,String resource,String field,boolean targeted,Conversion conversion) {
        public boolean accepts(Key key,String owner,String initialOwner,String initialTenant,String target) {
            if (!source.equals(key.source()) || !resource.equals(key.resource()) || !field.equals(key.field())
                    || key.targetId()==null || key.targetId().isBlank() || owner==null || owner.isBlank()
                    || targeted!=(target!=null) || targeted && !target.equals(key.targetId())
                    || initialTenant!=null && !initialTenant.equals(key.resourceTenantId())) return false;
            if (!targeted) return conversion!=null && conversion.allows(initialOwner,initialTenant,key,owner);
            return owner.equals(initialOwner) && Objects.equals(initialTenant,key.resourceTenantId());
        }
    }

    /** 使用来源库的事务管理器。 */
    public FileBindings(JdbcTemplate db, PlatformTransactionManager manager, ObjectMapper json, Clock clock,
                        java.util.Map<String,BindingRule> rules) {
        this.rules=java.util.Map.copyOf(rules);
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.json = json;
        this.clock = clock;
    }

    /** 操作号与业务意图绑定，重复请求由调用方查单。 */
    public boolean begin(String requestId, String actor, String digest) {
        return begin(requestId,actor,digest,null,null);
    }

    /** 将最小复核上下文和操作号原子登记。 */
    public boolean begin(String requestId,String actor,String digest,String purpose,String target) {
        return begin(requestId,actor,digest,purpose,target,null);
    }

    /** 查单上下文同时索引待消费凭证，供来源清理核实使用。 */
    public boolean begin(String requestId,String actor,String digest,String purpose,String target,String upload) {
        return Boolean.TRUE.equals(tx.execute(s -> {
            try {
                db.update("INSERT INTO fw_file_operation VALUES(?,?,?,?,'PENDING',1,?,NULL,NULL,?)",
                        requestId, actor, hash(actor), digest, clock.millis() + 60000, clock.millis());
            } catch (DuplicateKeyException duplicate) {
                String known=db.queryForObject("""
                        SELECT intent_digest FROM fw_file_operation WHERE actor_hash=? AND request_id=? FOR UPDATE
                        """,String.class,hash(actor),requestId);
                if (!digest.equals(known)) throw new IntentConflict();
                return false;
            }
            if (purpose!=null) db.update("INSERT INTO fw_file_source_request VALUES(?,?,?,?,?)",
                    hash(actor),requestId,purpose,target,upload);
            return true;
        }));
    }

    /** 请求号已被另一意图占用。 */
    public static final class IntentConflict extends IllegalStateException {}

    /** 限原主体查询，不包含原请求正文。 */
    public Operation operation(String requestId, String actor) {
        return db.queryForObject("SELECT * FROM fw_file_operation WHERE request_id=? AND actor_hash=?",
                (r,n) -> new Operation(r.getString("state"), r.getString("result_id"), r.getString("result_version")),
                requestId, hash(actor));
    }

    /** 查单的最小结果。 */
    public record Operation(String state, String id, String version) {}

    /** 仅限已确认回滚或被收回的过期租约。 */
    public boolean fail(String id, String actor, long lease, boolean rolledBack) {
        return Boolean.TRUE.equals(tx.execute(s -> db.update("""
                UPDATE fw_file_operation SET state='FAILED',lease_version=lease_version+1,changed_at=?
                WHERE request_id=? AND actor_hash=? AND state='PENDING' AND lease_version=? AND (lease_until<=? OR ?)
                """,clock.millis(),id,hash(actor),lease,clock.millis(),rolledBack) == 1));
    }

    /** 上传登记后只允许完全相同的请求查询已有结果，取消墓碑不能恢复。 */
    public String register(Registration upload) {
        var rule=rules.get(upload.purpose());
        require(rule!=null && rule.targeted()==(upload.targetId()!=null));
        String payload = encode(upload);
        if (!upload.expiresAt().isAfter(clock.instant())) return resolve(upload.uploadId(), "EXPIRE");
        return tx.execute(s -> {
            try {
                db.update("INSERT INTO fw_file_binding VALUES(?,?,'READY',NULL,?,?)",upload.uploadId(),payload,
                        upload.expiresAt().toEpochMilli(),upload.fileId());
            } catch (DuplicateKeyException duplicate) {
                // 另一事务可能已先取消、消费或完成登记。
            }
            return db.queryForObject("SELECT * FROM fw_file_binding WHERE upload_id=? FOR UPDATE",(r,n) -> {
                String stored = r.getString("payload");
                require(stored == null || stored.equals(payload));
                return r.getString("state");
            }, upload.uploadId());
        });
    }

    /** 取消和过期与绑定互斥。不存在的查询不能被解释为可清理。 */
    public String resolve(String id, String intent) {
        return tx.execute(s -> {
            if (!"QUERY".equals(intent)) {
                boolean expire = "EXPIRE".equals(intent);
                require(expire || "CANCEL".equals(intent));
                String terminal = expire ? "EXPIRED" : "CANCELLED";
                try {
                    db.update("INSERT INTO fw_file_binding VALUES(?,NULL,?,NULL,NULL,NULL)",id,terminal);
                } catch (DuplicateKeyException duplicate) {
                    db.update("UPDATE fw_file_binding SET state=? WHERE upload_id=? AND state='READY' AND (expires_at<=? OR ?)",
                            terminal,id,clock.millis(),!expire);
                }
            }
            return db.query("SELECT state FROM fw_file_binding WHERE upload_id=? FOR UPDATE",
                    (r,n)-> r.getString(1),id).stream().findFirst().orElse("UNKNOWN");
        });
    }

    /** 无图片变更时只记录业务结果，不触碰字段水位及发件箱。 */
    public void commit(String requestId, long lease, String actor, String targetId, String resultVersion) {
        require(TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.hasResource(Objects.requireNonNull(db.getDataSource())));
        require(db.update("""
                UPDATE fw_file_operation SET state='COMMITTED',result_id=?,result_version=?,changed_at=?
                WHERE request_id=? AND actor_hash=? AND state='PENDING' AND lease_version=? AND lease_until>?
                """,targetId,resultVersion,clock.millis(),requestId,hash(actor),lease,clock.millis()) == 1);
    }

    /** 在业务事务内、锁定业务目标并复核字段资格后替换或解除引用。 */
    public Event bind(String requestId, long lease, Actor actor, Key key, String owner,
                      String purpose, String expectedTarget, String uploadId, String resultVersion) {
        require(TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.hasResource(Objects.requireNonNull(db.getDataSource())));
        var rule=rules.get(purpose);
        require(rule!=null && rule.source().equals(key.source()) && rule.resource().equals(key.resource())
                && rule.field().equals(key.field()) && key.targetId()!=null && !key.targetId().isBlank()
                && (!"TENANT".equals(actor.domain()) || actor.tenant()!=null && actor.tenant().equals(key.resourceTenantId())));
        commit(requestId, lease, actor.key(), key.targetId(), resultVersion);
        String keyText = encode(key);
        String hash = hash(keyText);
        // 首次绑定先原子建行，避免不同新键先锁同一主键间隙，再互相等待插入。
        if (uploadId != null) {
            db.update("""
                    INSERT INTO fw_file_reference(key_hash,business_key,generation,ref_id,file_id,owner_key)
                    VALUES(?,?,0,NULL,NULL,NULL) ON DUPLICATE KEY UPDATE key_hash=key_hash
                    """, hash, keyText);
        }
        var rows = db.query("SELECT * FROM fw_file_reference WHERE key_hash=? FOR UPDATE",
                (r,n)->new Version(r.getLong("generation"),r.getString("ref_id")),hash);
        if (rows.isEmpty()) {
            require(uploadId == null);
            return null;
        }
        Version last = rows.getFirst();
        if (last.refId == null && uploadId == null) return null;
        Binding current = null;
        if (uploadId != null) {
            Registration upload = db.queryForObject("SELECT payload FROM fw_file_binding WHERE upload_id=? AND state='READY' FOR UPDATE",
                    (r,n)->decode(r.getString(1), Registration.class),uploadId);
            require(upload != null && actor.key().equals(upload.actorKey()) && purpose.equals(upload.purpose())
                    && Objects.equals(upload.targetId(), expectedTarget)
                    && rule.accepts(key,owner,upload.ownerKey(),upload.resourceTenantId(),upload.targetId()));
            current = new Binding(UUID.randomUUID().toString(),upload.fileId(),uploadId);
            require(db.update("UPDATE fw_file_binding SET state='BOUND',ref_id=? WHERE upload_id=? AND state='READY' AND expires_at>?",
                    current.refId(),uploadId,clock.millis())==1);
        }
        Event event = new Event(UUID.randomUUID().toString(),key,actor.key(),owner,last.generation+1,last.refId,
                current,requestId,clock.instant());
        require(db.update("UPDATE fw_file_reference SET generation=?,ref_id=?,file_id=?,owner_key=? WHERE key_hash=? AND generation=?",
                event.generation(),current==null?null:current.refId(),current==null?null:current.fileId(),
                owner,hash,last.generation)==1);
        db.update("INSERT INTO fw_file_outbox VALUES(?,?,0,?,NULL,?)",event.eventId(),encode(event),clock.millis(),hash);
        return event;
    }

    /** 在事务外投递。失败或缺序保留原号，后续轮询补齐。 */
    public int deliver(Function<Event,Receipt> sender) {
        return deliverByAttempt((event, previous) -> sender.apply(event));
    }

    /** 按已领取的次数分派。并发轮询不得拿旧次数覆盖新一轮的投递。 */
    int deliverByAttempt(BiFunction<Event,Integer,Receipt> sender) {
        require(!TransactionSynchronizationManager.isActualTransactionActive());
        record Pending(Event event, int attempts) {}
        var events = db.query("SELECT payload,attempts FROM fw_file_outbox WHERE acknowledged IS NULL AND next_attempt<=? ORDER BY next_attempt LIMIT 50",
                (r,n)->new Pending(decode(r.getString(1),Event.class), r.getInt(2)),clock.millis());
        int count=0;
        for (var pending:events) {
            var event = pending.event();
            if (db.update("UPDATE fw_file_outbox SET next_attempt=?,attempts=attempts+1 WHERE event_id=? AND attempts=? AND next_attempt<=? AND acknowledged IS NULL",
                    clock.millis()+30000,event.eventId(),pending.attempts(),clock.millis())!=1) continue;
            Receipt receipt;
            try { receipt = sender.apply(event, pending.attempts()); }
            catch (RuntimeException unavailable) { continue; }
            if (receipt==null || receipt.eventId()==null) continue;
            if (receipt.eventId().equals(event.eventId()) && receipt.appliedGeneration()>=event.generation()
                    && java.util.Set.of("APPLIED","DUPLICATE","STALE").contains(receipt.state())) {
                tx.executeWithoutResult(status -> {
                    db.update("UPDATE fw_file_outbox SET acknowledged=? WHERE event_id=?",clock.millis(),event.eventId());
                    // 解绑后引用为空，仍要确认墓碑。迟到的回执不能推进后续代次。
                    db.update("UPDATE fw_file_reference SET confirmed_generation=? WHERE key_hash=? AND generation=?",
                            event.generation(),hash(encode(event.key())),event.generation());
                });
                count++;
            }
        }
        return count;
    }

    /** 业务字段当前代次。 */
    private record Version(long generation, String refId) {}

    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("文件凭证、操作状态或归属不符");
    }

    /** 稳定计算事件、键或内容摘要。 */
    public static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String encode(Object o) {
        try { return json.writeValueAsString(o); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    private <T> T decode(String s, Class<T> type) {
        try { return json.readValue(s,type); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
