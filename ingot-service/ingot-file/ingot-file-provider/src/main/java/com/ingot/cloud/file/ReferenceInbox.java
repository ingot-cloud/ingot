package com.ingot.cloud.file;

import java.util.Objects;

import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.FileBindings;
import lombok.RequiredArgsConstructor;
import java.util.concurrent.atomic.LongAdder;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;

/**
 * <p>单业务键按代次消费引用。缺序时仅保存载荷，补齐后顺序推进水位。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name="ingot.file.enabled", havingValue="true")
class ReferenceInbox {
    private final FileData data;
    private final FileSources sources;

    private final LongAdder conflicts=new LongAdder();

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void register(MeterRegistry registry) {
        FunctionCounter.builder("ingot.file.reference.conflicts",conflicts,LongAdder::doubleValue).register(registry);
    }

    Receipt apply(String source,Event event) {
        try {
            return receive(source,event);
        } catch (FileFailure bad) {
            if (bad.status==409) report(FileBindings.hash(data.encode(event.key())),event.generation(),data.encode(event));
            throw bad;
        }
    }

    /** 在消费事务回滚后单独记录，首次告警，重试仅累计次数。 */
    private void report(String hash,long generation,String payload) {
        conflicts.increment();
        long now=data.fileClock.millis();
        String id=FileBindings.hash(hash+":"+generation+":"+payload);
        try {
            data.db.update("INSERT INTO file_reference_conflict VALUES(?,?,?,?,?,1)",id,hash,generation,now,now);
            org.slf4j.LoggerFactory.getLogger(ReferenceInbox.class).error("引用代次冲突，等待来源核对 key={} generation={}",hash,generation);
        } catch (DuplicateKeyException duplicate) {
            data.db.update("UPDATE file_reference_conflict SET last_seen=?,occurrences=occurrences+1 WHERE fingerprint=?",now,id);
        }
    }

    private Receipt receive(String source,Event event) {
        access(event.key().source().equals(source));
        input(event.generation()>0);
        Receipt receipt=data.tx.execute(status->{
            String key=data.encode(event.key()), hash=FileBindings.hash(key);
            try {
                data.db.update("INSERT INTO file_reference VALUES(?,?,0,NULL,NULL,?)",hash,key,source);
            } catch (DuplicateKeyException known) {
                // 同一字段始终锁同一条水位记录。
            }
            long gen=data.db.queryForObject("SELECT generation FROM file_reference WHERE key_hash=? FOR UPDATE",Long.class,hash);
            String payload=data.encode(event);
            try {
                data.db.update("INSERT INTO file_inbox VALUES(?,?,?,?,false,false)",event.eventId(),hash,event.generation(),payload);
            } catch (DuplicateKeyException duplicate) {
                var prior=data.db.query("SELECT payload FROM file_inbox WHERE event_id=?",(r,n)->r.getString(1),event.eventId());
                state(prior.size()==1 && payload.equals(prior.getFirst()));
                if (gen>=event.generation()) return new Receipt(event.eventId(),"DUPLICATE",gen);
            }
            if (event.generation()>gen+1) return new Receipt(event.eventId(),"GAP",gen);
            state(event.generation()==gen+1);
            advance(hash,event);
            return new Receipt(event.eventId(),"APPLIED",gen+1);
        });
        if (!"APPLIED".equals(receipt.state())) return receipt;

        // 各代独立提交，后继冲突只冻结后继，不影响已验证的前序。
        String hash=FileBindings.hash(data.encode(event.key()));
        long applied=receipt.appliedGeneration();
        for (int i=0;i<50;i++) {
            long next=applied+1;
            try {
                if (!Boolean.TRUE.equals(data.tx.execute(t->{
                    long gen=data.db.queryForObject("SELECT generation FROM file_reference WHERE key_hash=? FOR UPDATE",Long.class,hash);
                    if (gen!=next-1) return false;
                    var rows=data.db.query("SELECT payload FROM file_inbox WHERE key_hash=? AND generation=? AND applied=false AND conflict=false",
                            (r,n)->data.decode(r.getString(1),Event.class),hash,next);
                    if (rows.isEmpty()) return false;
                    advance(hash,rows.getFirst());
                    return true;
                }))) break;
                applied=next;
            } catch (FileFailure bad) {
                if (bad.status>=500) throw bad;
                data.db.update("UPDATE file_inbox SET conflict=true WHERE key_hash=? AND generation=? AND applied=false",hash,next);
                report(hash,next,"pending");
                break;
            }
        }
        return new Receipt(event.eventId(),"APPLIED",applied);
    }

    private void advance(String hash,Event e) {
        String prior=data.db.queryForObject("SELECT ref_id FROM file_reference WHERE key_hash=?",String.class,hash);
        state(Objects.equals(prior,e.previousRefId()));
        String old=data.db.queryForObject("SELECT file_id FROM file_reference WHERE key_hash=?",String.class,hash);
        long now=data.fileClock.millis();
        Binding b=e.current();
        if (b!=null) {
            var rows=data.db.query("SELECT * FROM file_upload WHERE upload_id=? FOR UPDATE",data::row,b.uploadId());
            state(rows.size()==1);
            var row=rows.getFirst();
            var route=sources.route(row.input().purpose());
            access(e.actorKey().equals(row.actor()) && row.file().equals(b.fileId()) && e.key().source().equals(row.source())
                    && route.bindingRule().accepts(e.key(),e.ownerKey(),row.grant().ownerKey(),
                            row.grant().resourceTenantId(),row.input().targetId()));
            state(data.db.update("UPDATE file_upload SET state='BOUND' WHERE upload_id=? AND state IN ('READY','VALIDATING')",
                    b.uploadId())==1);
            state(data.db.update("UPDATE file_object SET state='ACTIVE',reservation=NULL,owner_key=? WHERE file_id=? AND reservation=? AND state='STAGED'",
                    e.ownerKey(),b.fileId(),b.uploadId())==1);
            if (!Objects.equals(row.grant().resourceTenantId(),e.key().resourceTenantId())) {
                FileCapacity.assignTenant(data,b.fileId(),e.key().resourceTenantId());
            }
            data.db.update("INSERT INTO file_link_history VALUES(?,?,?,?,?)",b.fileId(),hash,now,e.key().resource(),e.key().resourceTenantId());
            data.db.update("UPDATE file_catalog SET revision=revision+1,tenant_id=?,updated_at=? WHERE file_id=?",
                    e.key().resourceTenantId(),now,b.fileId());
        }
        data.db.update("UPDATE file_reference SET generation=?,ref_id=?,file_id=? WHERE key_hash=?",
                e.generation(),b==null?null:b.refId(),b==null?null:b.fileId(),hash);
        if (old!=null) {
            data.db.queryForObject("SELECT state FROM file_object WHERE file_id=? FOR UPDATE",String.class,old);
            if (data.db.queryForObject("SELECT COUNT(*) FROM file_reference WHERE file_id=?",Integer.class,old)==0) {
                data.db.update("UPDATE file_object SET state='ORPHAN' WHERE file_id=? AND state IN ('ACTIVE','DISABLED')",old);
                data.db.update("UPDATE file_catalog SET revision=revision+1,orphan_at=?,updated_at=? WHERE file_id=?",now,now,old);
            } else data.db.update("UPDATE file_catalog SET revision=revision+1,updated_at=? WHERE file_id=?",now,old);
        }
        data.db.update("UPDATE file_inbox SET applied=true,conflict=false WHERE event_id=?",e.eventId());
    }
}
