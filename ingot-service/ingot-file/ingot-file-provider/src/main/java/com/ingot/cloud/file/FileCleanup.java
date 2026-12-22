package com.ingot.cloud.file;

import java.time.*;
import java.util.*;

import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.oss.common.S3Client;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.GovernanceData.*;
import static com.ingot.cloud.file.api.FileManagement.*;

/**
 * <p>先取得排他标记，事务外核对全部来源，再进入不可恢复的删除阶段。失败保留定位和墓碑。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.business.enabled","ingot.file.management-enabled"},havingValue="true")
class FileCleanup {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(FileCleanup.class);
    private final FileData data;
    private final FileDirectory directory;
    private final BusinessSources sources;
    private final S3Client storage;
    private final FileConfiguration.Settings settings;
    private final boolean automatic;
    private static final FileDirectory.Filter ALL=new FileDirectory.Filter("1=1",Map.of());

    FileCleanup(FileData data,FileDirectory directory,BusinessSources sources,S3Client storage,
                FileConfiguration.Settings settings,@Value("${ingot.file.automatic-cleanup:false}") boolean automatic) {
        this.data=data;
        this.directory=directory;
        this.sources=sources;
        this.storage=storage;
        this.settings=settings;
        this.automatic=automatic;
    }

    static String schedule(FileData data,FileDirectory.Row row,String actor,String request,String kind) {
        if (FileMigrations.protectedCopy(data,row.id())) throw new FileFailure(409,"FileInUse");
        String job=UUID.randomUUID().toString();
        long now=data.fileClock.millis();
        state(data.db.update("""
            UPDATE file_catalog SET cleanup_id=?,revision=revision+1,updated_at=? WHERE file_id=? AND cleanup_id IS NULL AND revision=?
            """,job,now,row.id(),row.version())==1);
        data.db.update("INSERT INTO file_cleanup VALUES(?,?,?,?,?,'QUEUED',?,?,0,NULL)",job,row.id(),row.version()+1,
                actor,request,kind,now);
        return job;
    }

    /** 无人继续查询的单流上传。来源先封存凭证，绝不凭本地超时推断解绑。 */
    @Scheduled(fixedDelay=60000)
    void expireUploads() {
        if (!automatic) return;
        long now=data.fileClock.millis();
        var expired=data.db.query("""
            SELECT u.* FROM file_upload u JOIN file_object o ON o.file_id=u.file_id
            LEFT JOIN file_expiry_check x ON x.upload_id=u.upload_id
            WHERE (x.next_check IS NULL OR x.next_check<=?) AND u.state IN ('CREATED','RECEIVED','VALIDATING','READY') AND u.expires_at<=?
              AND o.state='STAGED' AND o.reservation=u.upload_id
              AND NOT EXISTS (SELECT 1 FROM file_multipart m WHERE m.upload_id=u.upload_id)
              AND NOT EXISTS (SELECT 1 FROM file_artifact a WHERE a.upload_id=u.upload_id)
              AND NOT EXISTS (SELECT 1 FROM file_operation p WHERE p.upload_id=u.upload_id AND p.state='PENDING' AND p.lease_until>?)
            ORDER BY COALESCE(x.next_check,0),u.expires_at,u.upload_id LIMIT 50
            """,data::row,now,now,now);
        for (var row:expired) {
            try {
                try {
                    data.db.update("INSERT INTO file_expiry_check VALUES(?,?,1)",row.id(),now+120000);
                } catch (org.springframework.dao.DuplicateKeyException busy) {
                    if (data.db.update("""
                            UPDATE file_expiry_check SET next_check=CAST(? AS DECIMAL(19,0))+LEAST(attempts,30)*120000,attempts=attempts+1
                            WHERE upload_id=? AND next_check<=?
                            """,now,row.id(),now)!=1) continue;
                }
                String terminal="EXPIRED";
                if (!LOCAL.equals(row.source())) {
                    var reply=sources.source(row.source()).references(Map.of("fileId",row.file(),"operationId",row.id(),
                            "expireUploadId",row.id()));
                    if (!row.id().equals(reply.required("uploadId").textValue())) continue;
                    terminal=reply.required("state").asText();
                    if (!Set.of("EXPIRED","CANCELLED").contains(terminal)) continue;
                }
                String state=terminal;
                data.tx.executeWithoutResult(tx->{
                    new OriginalWrites(data,settings,storage).terminate(row,state);
                    data.db.update("DELETE FROM file_expiry_check WHERE upload_id=?",row.id());
                    data.db.update("""
                        UPDATE file_operation SET state='FAILED',active_key=NULL,error_code='UploadExpired',
                        lease_version=lease_version+1,changed_at=? WHERE upload_id=? AND state='PENDING' AND lease_until<=?
                        AND EXISTS (SELECT 1 FROM file_upload WHERE upload_id=? AND state IN ('EXPIRED','CANCELLED'))
                        """,now,row.id(),now,row.id());
                });
            } catch (RuntimeException unknown) {
                LOG.warn("到期凭证待核对 upload={} error={}",row.id(),unknown.getClass().getSimpleName());
            }
        }
    }

    @Scheduled(fixedDelay=60000)
    void automatic() {
        if (!automatic) return;
        long now=data.fileClock.millis();
        var ids=data.db.queryForList("""
                SELECT c.file_id FROM file_catalog c JOIN file_object o ON c.file_id=o.file_id JOIN file_policy p ON p.policy_id=c.policy_id
                 WHERE c.cleanup_id IS NULL AND o.reservation IS NULL
                   AND NOT EXISTS (SELECT 1 FROM file_cleanup f WHERE f.file_id=c.file_id AND f.revision=c.revision AND f.error_code='CleanupBlocked' AND f.next_run>?)
                   AND (c.retain_until IS NULL OR c.retain_until<=?)
                   AND (o.state='TRASHED' AND c.purge_after<=? OR o.state='ORPHAN' AND c.orphan_at+p.orphan_days*86400000<=?)
                 ORDER BY c.updated_at LIMIT 50
                """,String.class,now,now,now,now);
        for (var id:ids) data.tx.executeWithoutResult(tx->{
            var row=directory.get(ALL,id,true);
            boolean trash="ORPHAN".equals(row.state());
            if (row.cleanup()!=null || row.reserved() || row.retain()!=null && row.retain()>now) return;
            if (trash) {
                if (row.links()!=0 || row.orphan()==null || row.orphan()+row.policy().settings().get("orphanDays").asLong()*DAY>now) return;
            } else if (!"TRASHED".equals(row.state()) || row.due()==null || row.due()>now) return;
            String request=UUID.randomUUID().toString();
            schedule(data,row,"file-cleanup",request,trash?"TRASH":"PURGE");
            audit(data,request,"file-cleanup",id,trash?"AUTO_TRASH":"AUTO_PURGE","QUEUED",null);
        });
    }

    /** 一次领取的清理作业，按尝试次数隔离过期工作者。 */
    private record Job(String id,String file,long revision,String actor,String request,String kind,int attempts) {}

    @Scheduled(fixedDelay=5000)
    void run() {
        long now=data.fileClock.millis();
        var jobs=data.db.query("""
                SELECT * FROM file_cleanup WHERE job_state IN ('QUEUED','RUNNING','FAILED') AND (error_code IS NULL OR error_code<>'CleanupBlocked') AND next_run<=?
                ORDER BY next_run LIMIT 8
                """,(r,n)->new Job(r.getString("job_id"),r.getString("file_id"),r.getLong("revision"),
                r.getString("actor_id"),r.getString("request_id"),r.getString("job_kind"),r.getInt("attempts")),now);
        for (var job:jobs) {
            if (data.db.update("""
                    UPDATE file_cleanup SET attempts=attempts+1,next_run=?,job_state='RUNNING',error_code=NULL
                    WHERE job_id=? AND next_run<=? AND attempts=? AND job_state<>'SUCCEEDED'
                    """,now+120000,job.id,now,job.attempts)!=1) continue;
            try { perform(job); }
            catch (Exception error) {
                LOG.error("文件清理未确认，保留对象及作业 job={} attempts={}",job.id,job.attempts+1);
                data.tx.executeWithoutResult(tx->{
                    var current=directory.get(ALL,job.file,true);
                    boolean blocked=job.attempts>=5 && !"PURGING".equals(current.state());
                    String code=blocked?"CleanupBlocked":error instanceof FileFailure?"SourcePending":"FileUnavailable";
                    if (data.db.update("""
                        UPDATE file_cleanup SET job_state='FAILED',error_code=?,next_run=?
                        WHERE job_id=? AND attempts=? AND job_state='RUNNING'
                        """,code,blocked?now+3600000:now+(30000L<<Math.min(job.attempts,6)),job.id,job.attempts+1)==1) {
                        if (blocked) data.db.update("UPDATE file_catalog SET cleanup_id=NULL WHERE file_id=? AND cleanup_id=?",job.file,job.id);
                        audit(data,job.request,job.actor,job.file,job.kind,"FAILED",null);
                    }
                });
            }
        }
    }

    private void perform(Job job) throws Exception {
        var snapshot=directory.get(ALL,job.file,false);
        var history=history(job.file);
        var upload=data.db.queryForObject("SELECT * FROM file_upload WHERE file_id=?",data::row,job.file);
        // 已绑定的业务对象必须有完整历史。即使来源均返回空，也不能把缺失的代次当作没有引用。
        if (!snapshot.local()) {
            state(Set.of("iam","member").contains(upload.source()));
            state(!"BOUND".equals(upload.state()) || !history.isEmpty());
            state(history.stream().allMatch(m->m.generation()>0 && m.key().source().equals(upload.source())));
            state(data.db.queryForObject("SELECT COUNT(*) FROM file_link_history WHERE file_id=?",Integer.class,job.file)==history.size());
        }
        for (String source:List.of("iam","member")) {
            var marks=history.stream().filter(h->h.key.source().equals(source)).toList();
            var reservations=source.equals(upload.source())?List.of(upload.id()):List.of();
            var probe=new HashMap<String,Object>(Map.of("fileId",job.file,"operationId",job.id,
                    "knownRefs",marks,"reservationIds",reservations));
            if (source.equals(upload.source()) && com.ingot.framework.file.Artifact.PURPOSE.equals(upload.input().purpose())) {
                probe.put("artifact",data.db.queryForObject("SELECT operation_id,task_id FROM file_artifact WHERE upload_id=?",
                        (r,n)->Map.of("operationId",r.getString(1),"taskId",r.getString(2)),upload.id()));
            }
            var reply=sources.source(source).references(probe);
            state("FREE".equals(reply.required("state").textValue()));
            long skew=Instant.parse(reply.required("checkedAt").asText()).toEpochMilli()-data.fileClock.millis();
            state(skew>=-30000 && skew<=30000);
            for (String key:List.of("refs","pendingUploadIds","pendingOperationIds"))
                state(reply.required(key).isArray() && reply.get(key).isEmpty());
            var actual=reply.required("watermarks");
            state(actual.isArray() && actual.size()==marks.size());
            for (var mark:marks) {
                boolean matches=false;
                for (var value:actual) if (value.required("generation").asLong()==mark.generation &&
                        data.json.treeToValue(value.required("key"),Key.class).equals(mark.key)) matches=true;
                state(matches);
            }
        }
        boolean trash="TRASH".equals(job.kind);
        data.tx.executeWithoutResult(tx->{
            var row=directory.get(ALL,job.file,true);
            long now=data.fileClock.millis();
            state(data.db.queryForObject("SELECT COUNT(*) FROM file_cleanup WHERE job_id=? AND attempts=? AND job_state='RUNNING' AND next_run>?",
                    Integer.class,job.id,job.attempts+1,now)==1);
            // 到期且未持有派生租约的失败任务可撤销，恢复扫描不会再领取孤立或回收对象。
            data.db.update("""
                    DELETE FROM file_image_job WHERE file_id=? AND next_run<=?
                    AND NOT EXISTS (SELECT 1 FROM file_variant WHERE file_id=? AND lease_until>?)
                    """,job.file,now,job.file,now);
            state(job.id.equals(row.cleanup()) && job.revision==row.version() && snapshot.version()==row.version()
                    && row.links()<=(row.local()?1:0) && !row.reserved() && (row.retain()==null || row.retain()<=now)
                    && history.equals(history(job.file)) && clear(job.file,upload.id()));
            if (trash) {
                state("ORPHAN".equals(row.state()) && row.orphan()!=null && row.orphan()+row.policy().settings().get("orphanDays").asLong()*DAY<=now && row.links()==0);
                data.db.update("UPDATE file_object SET state='TRASHED' WHERE file_id=?",job.file);
                data.db.update("UPDATE file_catalog SET trashed_at=?,purge_after=? WHERE file_id=?",now,
                        now+row.policy().settings().get("trashDays").asLong()*DAY,job.file);
                finish(job);
            } else {
                state(Set.of("TRASHED","PURGING").contains(row.state()) && row.due()!=null && now>=row.due());
                if (row.local()) data.db.update("UPDATE file_reference SET ref_id=NULL,file_id=NULL,generation=generation+1 WHERE file_id=? AND source_id='file'",job.file);
                data.db.update("UPDATE file_object SET state='PURGING' WHERE file_id=?",job.file);
            }
        });
        if (trash) return;
        String bucket=FileMigrations.bucketFor(data,settings,upload.file());
        for (Size size:Size.values()) storage.removeObject(bucket,upload.path(size));
        storage.removeObject(bucket,upload.path());
        data.tx.executeWithoutResult(tx->{
            state(data.db.update("UPDATE file_object SET state='PURGED' WHERE file_id=? AND state='PURGING'",job.file)==1);
            FileCapacity.purge(data,job.file);
            data.db.update("DELETE FROM file_variant WHERE file_id=?",job.file);
            finish(job);
        });
    }

    /** 来源已知的业务字段和代次，解绑墓碑也参与核对。 */
    private record Mark(String refId,Key key,long generation) {}
    private List<Mark> history(String id) {
        return data.db.query("""
                SELECT r.ref_id,r.business_key,r.generation FROM file_reference r JOIN file_link_history h ON r.key_hash=h.key_hash
                WHERE h.file_id=? AND r.source_id<>'file' ORDER BY r.key_hash
                """,(r,n)->new Mark(r.getString(1),data.decode(r.getString(2),Key.class),r.getLong(3)),id);
    }
    private boolean clear(String file,String upload) {
        return data.db.queryForObject("""
                SELECT COUNT(*) FROM file_link_history h WHERE h.file_id=? AND (
                EXISTS (SELECT 1 FROM file_inbox i WHERE i.key_hash=h.key_hash AND (i.applied=false OR i.conflict=true))
                OR EXISTS (SELECT 1 FROM file_reference_conflict c WHERE c.key_hash=h.key_hash))
                """,Integer.class,file)==0
                && data.db.queryForObject("SELECT COUNT(*) FROM file_operation WHERE upload_id=? AND state='PENDING'",Integer.class,upload)==0
                && data.db.queryForObject("SELECT COUNT(*) FROM file_put WHERE upload_id=?",Integer.class,upload)==0
                && data.db.queryForObject("SELECT COUNT(*) FROM file_variant_put WHERE file_id=?",Integer.class,file)==0
                && data.db.queryForObject("SELECT COUNT(*) FROM file_image_job WHERE file_id=?",Integer.class,file)==0
                && data.db.queryForObject("SELECT COUNT(*) FROM file_variant WHERE file_id=? AND lease_until>?",
                        Integer.class,file,data.fileClock.millis())==0;
    }
    private void finish(Job job) {
        state(data.db.update("UPDATE file_cleanup SET job_state='SUCCEEDED',error_code=NULL WHERE job_id=? AND attempts=? AND job_state='RUNNING'",
                job.id,job.attempts+1)==1);
        state(data.db.update("UPDATE file_catalog SET revision=revision+1,cleanup_id=NULL,updated_at=? WHERE file_id=? AND cleanup_id=? AND revision=?",
                data.fileClock.millis(),job.file,job.id,job.revision)==1);
        audit(data,job.request,job.actor,job.file,job.kind,"SUCCEEDED",null);
    }
}
