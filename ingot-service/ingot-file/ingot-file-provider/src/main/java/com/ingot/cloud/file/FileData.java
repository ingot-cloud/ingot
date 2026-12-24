package com.ingot.cloud.file;

import java.time.Clock;
import java.util.*;
import java.util.function.Function;

import com.ingot.framework.audit.AuditClient;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.FileBindings;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * <p>文件库操作号和上传快照，所有网络调用在本地事务外完成。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor(onConstructor_ = @org.springframework.beans.factory.annotation.Autowired)
@ConditionalOnProperty(name="ingot.file.enabled", havingValue="true")
class FileData {
    final JdbcTemplate db;
    final TransactionTemplate tx;
    final ObjectMapper json;
    final Clock fileClock;
    final FileConfiguration.Spaces spaces;
    final AuditClient audit;

    FileData(JdbcTemplate db, TransactionTemplate tx, ObjectMapper json, Clock fileClock, FileConfiguration.Spaces spaces) {
        this(db, tx, json, fileClock, spaces, AuditClient.local());
    }

    /** 存储定位从服务端分配的 fileId 计算，调用方不能指定。 */
    record Row(String id,String file,String actor,String source,UploadInput input,Grant grant,
               String state,long expires,String digest,long received) {
        Upload view() {
            return new Upload(id,input.purpose(),MultipartUploads.multi(input)?"MULTIPART":"SINGLE",state,java.time.Instant.ofEpochMilli(expires),
                    grant.maxBytes(),received,"BOUND".equals(state)?file:null);
        }
        String path() { return "original/"+file; }
        String path(Size size) { return "v1/"+file+"/"+size+".png"; }
    }

    String encode(Object o) {
        try { return json.writeValueAsString(o); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    <T> T decode(String value,Class<T> type) {
        try { return json.readValue(value,type); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    Row row(java.sql.ResultSet r,int n) throws java.sql.SQLException {
        return new Row(r.getString("upload_id"),r.getString("file_id"),r.getString("actor_key"),
                r.getString("source_id"),decode(r.getString("declaration"),UploadInput.class),
                decode(r.getString("grant_json"),Grant.class),r.getString("state"),r.getLong("expires_at"),
                r.getString("digest"),r.getLong("received"));
    }
    Row get(String id, Actor actor) {
        var rows=db.query("SELECT * FROM file_upload WHERE upload_id=?",this::row,id);
        FileFailure.found(!rows.isEmpty() && rows.getFirst().actor().equals(actor.key()));
        return rows.getFirst();
    }


    /** active_key 限制同一会话同类操作只有一个未决意图。租约代次隔离迟到执行者。 */
    record Work(String key,String uploadId,String kind,String phase,long version) {}

    private Work work(java.sql.ResultSet r,int n) throws java.sql.SQLException {
        return new Work(r.getString("request_id"),r.getString("upload_id"),r.getString("kind"),
                r.getString("phase"),r.getLong("lease_version"));
    }

    Work pending(String id,Actor actor) {
        var rows=db.query("SELECT * FROM file_operation WHERE request_id=? AND actor_key=?",this::work,
                storageKey(actor,id),actor.key());
        FileFailure.found(rows.size()==1);
        return rows.getFirst();
    }

    /** 仅在同一身份查询时续办，不持有用户令牌进行后台重放。 */
    void resume(Actor actor,String uploadId,String requestedKey,Function<Work,Object> fn) {
        long now=fileClock.millis();
        var candidates=db.query("SELECT * FROM file_operation WHERE upload_id=? AND actor_key=? AND state='PENDING' AND lease_until<=? ORDER BY kind",
                this::work,uploadId,actor.key(),now);
        for (var w:candidates) {
            if (requestedKey!=null && !requestedKey.equals(w.key)) continue;
            if (db.update("UPDATE file_operation SET lease_version=lease_version+1,lease_until=? WHERE request_id=? AND state='PENDING' AND lease_version=? AND lease_until<=?",
                    now+60000,w.key,w.version,now)==1) {
                var claimed=db.queryForObject("SELECT * FROM file_operation WHERE request_id=?",this::work,w.key);
                if (claimed!=null && claimed.version==w.version+1) {
                    try { execute(claimed,fn); }
                    catch (FileFailure rejected) {
                        if (rejected.status==429 || rejected.status>=500) throw rejected;
                        // 终态已单独落库，查询返回原操作的 FAILED，而非让调用者猜测。
                    }
                }
            }
        }
    }

    /** 修复已经失去执行者且尚未向来源提交的本地步骤。已登记或可能在途的操作只按原身份核对。 */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000)
    void retireExpired() {
        long now=fileClock.millis();
        var work=db.query("SELECT o.* FROM file_operation o JOIN file_upload u ON o.upload_id=u.upload_id " +
                "WHERE o.state='PENDING' AND o.kind='complete' AND o.phase IN ('START','VALIDATE') " +
                "AND u.expires_at<=? AND o.lease_until<=? LIMIT 50",this::work,now,now);
        for (var w:work) {
            db.update("UPDATE file_operation SET state='FAILED',active_key=NULL,error_code='UploadExpired',"+
                    "lease_version=lease_version+1,changed_at=? WHERE request_id=? AND lease_version=? AND lease_until<=? "+
                    "AND phase IN ('START','VALIDATE') AND state='PENDING'",now,w.key,w.version,now);
        }
    }

    void stage(Work w,String phase,Runnable update) {
        tx.executeWithoutResult(t->{
            FileFailure.state(db.update("UPDATE file_operation SET phase=?,changed_at=? WHERE request_id=? AND state='PENDING' AND lease_version=? AND lease_until>?",
                    phase,fileClock.millis(),w.key,w.version,fileClock.millis())==1);
            update.run();
        });
    }

    static String storageKey(Actor actor,String id) {
        FileFailure.input(id!=null && id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"));
        return FileBindings.hash(actor.key()+":"+id);
    }

    Map<String,Object> operation(String id,Actor actor) {
        String requestId=storageKey(actor,id);
        var rows=db.query("SELECT * FROM file_operation WHERE request_id=? AND actor_key=?",(r,n)->{
            Map<String,Object> result=new LinkedHashMap<>();
            result.put("requestId",id);
            result.put("state",r.getString("state"));
            if (r.getString("result_json")!=null) result.put("result",decode(r.getString("result_json"),Object.class));
            if (r.getString("error_code")!=null) result.put("errorCode",r.getString("error_code"));
            return result;
        }, requestId,actor.key());
        FileFailure.found(!rows.isEmpty());
        return rows.getFirst();
    }


    Object write(String id,Actor actor,String uploadId,String intent,Function<Work,Object> fn) {
        String key=storageKey(actor,id),kind=intent.substring(0,intent.indexOf(':'));
        String hash=FileBindings.hash(actor.key()+":"+intent);
        var w=new Work(key,uploadId,kind,"START",1);
        long now=fileClock.millis();
        try {
            db.update("INSERT INTO file_operation VALUES(?,?,?,?,?,'PENDING',NULL,NULL,?,'START',1,?,?)",
                    key,actor.key(),hash,uploadId,kind,now,"manage".equals(kind)?Long.MAX_VALUE:now+60000,kind+":"+uploadId);
        } catch (DuplicateKeyException duplicate) {
            var existing=db.queryForList("SELECT intent_digest FROM file_operation WHERE request_id=?",String.class,key);
            FileFailure.state(existing.size()==1);
            if (!hash.equals(existing.getFirst())) throw new FileFailure(409,"IdempotencyConflict");
            FileFailure.state(!"manage".equals(kind));
            var prior=operation(id,actor);
            FileFailure.state("COMMITTED".equals(prior.get("state")));
            return prior.get("result");
        }
        return execute(w,fn);
    }

    private Object execute(Work w,Function<Work,Object> fn) {
        try {
            Object result=fn.apply(w);
            // 治理查单只保留状态、逐项结果和作业号，不留存可过期的公开路径、权限快照或文件详情。
            Object receipt=result;
            if ("manage".equals(w.kind())) {
                if (result instanceof FileFailure rejected) {
                    FileFailure.state(db.update("UPDATE file_operation SET state='FAILED',error_code=?,active_key=NULL,changed_at=? WHERE request_id=? AND state='PENDING' AND lease_version=?",
                            rejected.code,fileClock.millis(),w.key,w.version)==1);
                    return rejected;
                }
                receipt=Map.of();
                if (result instanceof Map<?,?> value) {
                    if (value.get("share") instanceof Map<?,?> share && share.get("id") instanceof String shareId)
                        receipt=Map.of("shareId",shareId);
                    if (value.get("jobId") instanceof String id) receipt=Map.of("jobId",id);
                    if (value.get("items") instanceof List<?> items) receipt=Map.of("items",items);
                }
            }
            FileFailure.state(db.update("UPDATE file_operation SET state='COMMITTED',result_json=?,active_key=NULL,changed_at=? WHERE request_id=? AND state='PENDING' AND lease_version=? AND lease_until>?",
                    encode(receipt),fileClock.millis(),w.key,w.version,fileClock.millis())==1);
            return result;
        } catch (RuntimeException failure) {
            if (failure instanceof FileFailure f && f.status<500 && f.status!=429) {
                db.update("UPDATE file_operation SET state='FAILED',error_code=?,active_key=NULL,changed_at=? WHERE request_id=? AND state='PENDING' AND lease_version=? AND lease_until>?",
                        f.code,fileClock.millis(),w.key,w.version,fileClock.millis());
            } else {
                db.update("UPDATE file_operation SET lease_until=0 WHERE request_id=? AND state='PENDING' AND lease_version=?",w.key,w.version);
            }
            throw failure;
        }
    }
}
