package com.ingot.cloud.file;

import java.io.*;
import java.security.MessageDigest;
import java.util.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.cloud.file.api.FileProtocol.Size;
import com.ingot.framework.file.FileBindings;
import com.ingot.framework.oss.common.S3Client;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.GovernanceData.*;

/**
 * <p>同一私有端点的受管桶迁移。复制不占数据库锁，切换时复核工作代次和目录版本。</p>
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.management-enabled"},havingValue="true")
class FileMigrations {
    private final FileData data;
    private final FileConfiguration.Settings settings;
    private final S3Client storage;

    private static String bucket(FileData d,FileConfiguration.Settings cfg,String id) {
        if ("default".equals(id)) return cfg.bucket();
        var row=d.db.queryForMap("SELECT config_ref,driver FROM file_storage WHERE storage_id=?",id);
        String alias=(String)row.get("config_ref"),name=d.spaces.buckets().get(alias);
        if (name==null || cfg.bucket().equals(name) || !cfg.driver().equals(row.get("driver"))
                || !cfg.driver().equals(String.valueOf(d.spaces.aliases().get(alias)))) throw unavailable();
        return name;
    }

    static String bucketFor(FileData d,FileConfiguration.Settings cfg,String file) {
        var id=d.db.queryForObject("SELECT storage_id FROM file_catalog WHERE file_id=?",String.class,file);
        return currentBucket(d,cfg,id);
    }

    static String currentBucket(FileData d,FileConfiguration.Settings cfg,String id) {
        String name=bucket(d,cfg,id);
        var bindings=d.db.queryForList("SELECT bucket_hash FROM file_bucket_binding WHERE storage_id=?",String.class,id);
        if (bindings.isEmpty()?!"default".equals(id):!bindings.getFirst().equals(hash(cfg,name))) throw unavailable();
        return name;
    }

    private static String hash(FileConfiguration.Settings cfg,String bucket) {
        return FileBindings.hash(cfg.driver()+":"+cfg.endpoint()+"/"+bucket);
    }

    static boolean busy(FileData d,String id) {
        return !d.db.queryForList("""
                SELECT job_id FROM file_migration WHERE (source_id=? OR target_id=?)
                AND (job_state IN ('QUEUED','RUNNING') OR error_code='FileUnavailable') LIMIT 1 FOR UPDATE
                """,id,id).isEmpty();
    }

    static boolean protectedCopy(FileData d,String file) {
        return !d.db.queryForList("SELECT storage_id FROM file_replica WHERE file_id=? LIMIT 1 FOR UPDATE",file).isEmpty();
    }

    private record Item(String id,long revision,long version,String tenant,String digest,long bytes,boolean retained) {}

    /** 仅形成清单。不接收浏览器提供的对象键、桶或摘要。 */
    private static List<Item> inspect(FileData d,String from,String to) {
        return d.db.query("""
                SELECT c.*,o.content_version,o.state,u.digest,r.used_bytes AS retained,r.retire_at,
                (SELECT COUNT(*) FROM file_image_job j WHERE j.file_id=c.file_id) AS deriving
                FROM file_catalog c JOIN file_object o ON o.file_id=c.file_id JOIN file_upload u ON u.file_id=c.file_id
                LEFT JOIN file_replica r ON r.file_id=c.file_id AND r.storage_id=?
                WHERE c.storage_id=? AND o.state<>'PURGED' ORDER BY c.file_id FOR UPDATE
                """,(r,n)->{
            long bytes=r.getLong("used_bytes");
            boolean existing=r.getObject("retained")!=null;
            if (r.getString("cleanup_id")!=null || r.getLong("reserved_bytes")!=0 || r.getInt("deriving")!=0
                    || !Set.of("ACTIVE","DISABLED","ORPHAN","TRASHED").contains(r.getString("state"))
                    || existing && (r.getLong("retained")!=bytes || r.getLong("retire_at")<=0))
                throw new FileFailure(409,"FileInUse");
            return new Item(r.getString("file_id"),r.getLong("revision"),r.getLong("content_version"),
                    r.getString("tenant_id"),r.getString("digest"),bytes,existing);
        },to,from);
    }

    static Object plan(FileData d,FileConfiguration.Settings cfg,ManagementGate.Rights auth,String from,
                       ObjectNode body,String request,String reason) {
        keys(body,"expectedVersion","targetStorageId","reason");
        String to=text(body,"targetStorageId");
        input(!from.equalsIgnoreCase(to) && to.matches("[a-z0-9-]{1,36}"));
        var spaces=d.db.queryForList("SELECT * FROM file_storage WHERE storage_id IN (?,?) ORDER BY storage_id FOR UPDATE",from,to);
        found(spaces.size()==2);
        for (var s:spaces) {
            String id=(String)s.get("storage_id");
            found(id.equals(from)||id.equals(to));
            if (id.equals(from)) revision(s.get("revision").toString().equals(text(body,"expectedVersion")));
            state((id.equals(from)?"DRAINING":"ACTIVE").equals(s.get("status")) && !busy(d,id));
        }
        String source=hash(cfg,bucket(d,cfg,from)),target=hash(cfg,bucket(d,cfg,to));
        state(!source.equals(target));
        var list=inspect(d,from,to);
        var totals=new TreeMap<String,Long>();
        for (var item:list) {
            auth.require("migrate",item.tenant);
            if (item.bytes>0 && !item.retained) totals.merge(Objects.toString(item.tenant,""),item.bytes,Long::sum);
        }
        // 计划核完后同事务占用目标额度。源仍按原值计费，可直接反向迁移。
        for (var entry:totals.entrySet()) FileCapacity.book(d,to,entry.getKey(),0,entry.getValue());
        for (var binding:Map.of(from,source,to,target).entrySet()) {
            var prior=d.db.queryForList("SELECT bucket_hash FROM file_bucket_binding WHERE storage_id=?",String.class,binding.getKey());
            if (prior.isEmpty()) d.db.update("INSERT INTO file_bucket_binding VALUES(?,?)",binding.getKey(),binding.getValue());
            else state(binding.getValue().equals(prior.getFirst()));
        }
        String job="m-"+UUID.randomUUID().toString().replace("-","");
        d.db.update("INSERT INTO file_migration VALUES(?,?,?,?,?,?,?,'QUEUED',?,NULL,NULL)",
                job,from,to,source,target,auth.actor().member(),request,d.fileClock.millis());
        for (var item:list) {
            if (item.bytes==0) continue;
            state(item.digest!=null);
            d.db.update("INSERT INTO file_migration_item VALUES(?,?,?,?,?,'PENDING')",job,item.id,item.revision,item.version,item.digest);
            if (!item.retained) d.db.update("INSERT INTO file_replica VALUES(?,?,?,0,?,?,?,NULL)",
                    to,item.id,item.tenant,item.bytes,target,job);
            else state(d.db.update("UPDATE file_replica SET retire_at=NULL,job_id=? WHERE storage_id=? AND file_id=? AND bucket_hash=?",
                    job,to,item.id,target)==1);
        }
        d.db.update("UPDATE file_storage SET revision=revision+1 WHERE storage_id=?",from);
        String audit=audit(d,request,auth.actor().member(),null,"STORAGE_MIGRATE","QUEUED",reason);
        d.db.update("INSERT INTO file_storage_audit VALUES(?,?,NULL)",audit,from);
        return Map.of("jobId",job);
    }

    /** 进度与操作回执使用同一授权范围，任一文件不可见时不披露作业是否存在。 */
    static Map<String,Object> visibleJob(FileData d,String job,FileDirectory directory,ManagementGate.Rights auth) {
        auth.require("migrate",null);
        var scope=directory.scoped(auth,"LIST","migrate",null);
        var args=new HashMap<>(scope.args());
        args.put("job",job);
        var result=new NamedParameterJdbcTemplate(d.db).queryForList("""
                SELECT j.job_state,j.error_code,j.next_run,COUNT(i.file_id) AS total,
                SUM(CASE WHEN i.item_state='SWITCHED' THEN 1 ELSE 0 END) AS done,
                SUM(CASE WHEN i.file_id IS NULL OR
                """+scope.where()+"""
                THEN 0 ELSE 1 END) AS hidden FROM file_migration j
                LEFT JOIN file_migration_item i ON i.job_id=j.job_id
                LEFT JOIN file_catalog c ON c.file_id=i.file_id LEFT JOIN file_upload u ON u.file_id=c.file_id
                WHERE j.job_id=:job GROUP BY j.job_state,j.error_code,j.next_run
                """,args);
        scope.check(d.fileClock);
        found(result.size()==1 && ((Number)result.getFirst().get("hidden")).longValue()==0);
        return result.getFirst();
    }

    static Object status(FileData d,String job,FileDirectory directory,ManagementGate.Rights auth) {
        var row=visibleJob(d,job,directory,auth);
        var out=new LinkedHashMap<String,Object>();
        out.put("jobId",job);
        out.put("kind","MIGRATE");
        out.put("state",row.get("job_state"));
        out.put("total",((Number)row.get("total")).intValue());
        out.put("processed",((Number)row.get("done")).intValue());
        if (row.get("error_code")!=null) out.put("errorCode",row.get("error_code"));
        if ("FileUnavailable".equals(row.get("error_code"))) out.put("retryAt",iso(((Number)row.get("next_run")).longValue()));
        return out;
    }

    private record Job(String id,String from,String to,String sourceHash,String targetHash,String worker) {}

    @Scheduled(fixedDelay=3000)
    void run() {
        if (!data.spaces.migrationEnabled()) return;
        long now=data.fileClock.millis();
        var jobs=data.db.query("""
                SELECT * FROM file_migration WHERE next_run<=? AND (job_state IN ('QUEUED','RUNNING')
                OR error_code='FileUnavailable') ORDER BY next_run LIMIT 2
                """,(r,n)->new Job(r.getString("job_id"),r.getString("source_id"),r.getString("target_id"),
                r.getString("source_bucket"),r.getString("target_bucket"),UUID.randomUUID().toString()),now);
        for (var job:jobs) {
            if (data.db.update("""
                    UPDATE file_migration SET job_state='RUNNING',worker_id=?,next_run=?,error_code=NULL
                    WHERE job_id=? AND next_run<=? AND (job_state IN ('QUEUED','RUNNING') OR error_code='FileUnavailable')
                    """,job.worker,now+300000,job.id,now)!=1) continue;
            try {
                String from=bucket(data,settings,job.from),to=bucket(data,settings,job.to);
                state(job.sourceHash.equals(hash(settings,from)) && job.targetHash.equals(hash(settings,to)));
                var files=data.db.queryForList("""
                        SELECT file_id FROM file_migration_item WHERE job_id=? AND item_state='PENDING'
                        ORDER BY file_id LIMIT 8
                        """,String.class,job.id);
                for (var file:files) copy(job,file,from,to);
                finish(job);
            } catch (Exception error) {
                log.warn("迁移暂停，保留两侧对象并等待复核 job={}",job.id);
                data.db.update("""
                        UPDATE file_migration SET job_state='FAILED',error_code='FileUnavailable',next_run=?,worker_id=NULL
                        WHERE job_id=? AND worker_id=?
                        """,data.fileClock.millis()+30000,job.id,job.worker);
            }
        }
        retire();
    }

    private void copy(Job j,String file,String from,String to) throws Exception {
        var row=data.db.queryForObject("SELECT * FROM file_upload WHERE file_id=?",data::row,file);
        boolean reuse=data.db.queryForObject("SELECT used_bytes FROM file_replica WHERE file_id=? AND storage_id=? AND job_id=?",
                Long.class,file,j.to,j.id)>0;
        long bytes=row.received();
        transfer(from,to,row.path(),bytes,row.digest(),row.input().contentType(),reuse);
        var variants=data.db.queryForList("SELECT * FROM file_variant WHERE file_id=? AND bytes>0",file);
        for (var v:variants) {
            long length=((Number)v.get("bytes")).longValue();
            transfer(from,to,row.path(Size.valueOf((String)v.get("variant"))),length,(String)v.get("digest"),"image/png",reuse);
            bytes+=length;
        }
        long total=bytes;
        data.tx.executeWithoutResult(tx->{
            owned(j);
            var prior=data.db.queryForMap("""
                    SELECT c.*,o.content_version AS actual_version,i.revision AS expected,i.content_version AS planned,i.digest
                    FROM file_catalog c JOIN file_object o ON o.file_id=c.file_id
                    JOIN file_migration_item i ON i.file_id=c.file_id
                    WHERE i.job_id=? AND i.file_id=? AND i.item_state='PENDING' FOR UPDATE
                    """,j.id,file);
            state(total==(long)prior.get("used_bytes") && row.digest().equals(prior.get("digest")));
            String tenant=(String)prior.get("tenant_id");
            boolean valid=prior.get("revision").equals(prior.get("expected")) && prior.get("actual_version").equals(prior.get("planned"))
                    && j.from.equals(prior.get("storage_id")) && prior.get("cleanup_id")==null;
            if (!reuse) FileCapacity.book(data,j.to,Objects.toString(tenant,""),total,-total);
            if (valid) {
                FileShares.revokeFile(data,file);
                state(data.db.update("DELETE FROM file_replica WHERE storage_id=? AND file_id=? AND job_id=?",j.to,file,j.id)==1);
                data.db.update("INSERT INTO file_replica VALUES(?,?,?,?,0,?,?,NULL)",j.from,file,tenant,total,j.sourceHash,j.id);
                state(data.db.update("UPDATE file_catalog SET storage_id=?,revision=revision+1,updated_at=? WHERE file_id=?",
                        j.to,data.fileClock.millis(),file)==1);
            } else data.db.update("UPDATE file_replica SET used_bytes=?,reserved_bytes=0 WHERE storage_id=? AND file_id=?",total,j.to,file);
            data.db.update("UPDATE file_migration_item SET item_state=? WHERE job_id=? AND file_id=?",valid?"SWITCHED":"CONFLICT",j.id,file);
        });
    }

    private void transfer(String from,String to,String key,long bytes,String digest,String type,boolean reuse) throws Exception {
        if (!reuse) {
            try (var in=storage.getObject(from,key)) { storage.putObject(to,key,in,bytes,type); }
        }
        verify(from,key,bytes,digest);
        verify(to,key,bytes,digest);
    }

    private void verify(String bucket,String key,long size,String expected) throws Exception {
        var digest=MessageDigest.getInstance("SHA-256");
        long count=0;
        try (var in=storage.getObject(bucket,key)) {
            byte[] block=new byte[65536];
            for (int n;(n=in.read(block))!=-1;) {
                count+=n;
                state(count<=size);
                digest.update(block,0,n);
            }
        }
        state(count==size && expected.equals(HexFormat.of().formatHex(digest.digest())));
    }

    private void owned(Job j) {
        state(!data.db.queryForList("SELECT job_id FROM file_migration WHERE job_id=? AND worker_id=? AND next_run>? FOR UPDATE",
                j.id,j.worker,data.fileClock.millis()).isEmpty());
    }

    private void finish(Job j) {
        data.tx.executeWithoutResult(tx->{
            owned(j);
            var states=data.db.queryForList("SELECT DISTINCT item_state FROM file_migration_item WHERE job_id=?",String.class,j.id);
            if (states.contains("PENDING")) {
                data.db.update("UPDATE file_migration SET next_run=?,worker_id=NULL WHERE job_id=?",data.fileClock.millis(),j.id);
                return;
            }
            String end=states.contains("CONFLICT")?"FAILED":"SUCCEEDED";
            data.db.update("UPDATE file_migration SET job_state=?,error_code=?,worker_id=NULL WHERE job_id=?",
                    end,states.contains("CONFLICT")?"RevisionConflict":null,j.id);
            // 仅成功切换的源副本开始计时。冲突目标保留到下一次明确提交、重新核对摘要和版本。
            data.db.update("UPDATE file_replica SET retire_at=? WHERE job_id=? AND storage_id=?",data.fileClock.millis()+DAY,j.id,j.from);
            data.db.update("UPDATE file_replica SET retire_at=? WHERE job_id=? AND storage_id=?",Long.MAX_VALUE,j.id,j.to);
            var meta=data.db.queryForMap("SELECT actor_id,request_id FROM file_migration WHERE job_id=?",j.id);
            String id=audit(data,(String)meta.get("request_id"),(String)meta.get("actor_id"),null,"STORAGE_MIGRATE",end,null);
            data.db.update("INSERT INTO file_storage_audit VALUES(?,?,NULL)",id,j.from);
        });
    }

    /** 仅在回退窗口结束并复验当前副本后清理。清理中禁止把待删副本切回。 */
    private void retire() {
        long now=data.fileClock.millis();
        for (var r:data.db.queryForList("SELECT * FROM file_replica WHERE (retire_at>0 AND retire_at<=?) OR (retire_at<0 AND retire_at>=?) ORDER BY retire_at LIMIT 4",now,-now)) {
            String file=(String)r.get("file_id"),id=(String)r.get("storage_id");
            // 负值为清理租约，过期可重新核验。切回计划只接受尚未开始清理的正值。
            long claim=-(now+300000);
            if (data.db.update("UPDATE file_replica SET retire_at=? WHERE storage_id=? AND file_id=? AND retire_at=?",
                    claim,id,file,r.get("retire_at"))!=1) continue;
            try {
                String old=bucket(data,settings,id),current=bucketFor(data,settings,file);
                state(!old.equals(current) && hash(settings,old).equals(r.get("bucket_hash")));
                var row=data.db.queryForObject("SELECT * FROM file_upload WHERE file_id=?",data::row,file);
                verify(current,row.path(),row.received(),row.digest());
                for (var v:data.db.queryForList("SELECT * FROM file_variant WHERE file_id=? AND bytes>0",file))
                    verify(current,row.path(Size.valueOf((String)v.get("variant"))),((Number)v.get("bytes")).longValue(),(String)v.get("digest"));
                if (data.fileClock.millis()>=-claim) continue;
                for (var size:Size.values()) storage.removeObject(old,row.path(size));
                storage.removeObject(old,row.path());
                data.tx.executeWithoutResult(tx->{
                    state(data.db.update("DELETE FROM file_replica WHERE storage_id=? AND file_id=? AND retire_at=?",id,file,claim)==1);
                    FileCapacity.book(data,id,Objects.toString(r.get("tenant_id"),""),-(long)r.get("used_bytes"),0);
                });
            } catch (Exception failure) { log.warn("迁移副本清理待重试 file={}",file); }
        }
    }
}
