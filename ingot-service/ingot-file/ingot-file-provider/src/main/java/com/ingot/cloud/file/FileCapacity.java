package com.ingot.cloud.file;

import java.util.*;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;

/**
 * <p>容量与目录变更同事务提交。按文件、空间、归属顺序加锁，PUT 结果未知时继续保留额度。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name="ingot.file.enabled",havingValue="true")
class FileCapacity {
    static final long MAX_BYTES=9_007_199_254_740_991L;
    private final FileData data;

    /** <p>容量按原件和派生的实际字节计量，归属随来源验证通过的绑定变更。</p> */
    private record Balance(String storage,String tenant,long used,long reserved) {}

    static void reserve(FileData data,String file,long bytes) {
        input(bytes>0);
        adjust(data,file,0,bytes);
    }

    static void confirm(FileData data,String file,long bytes) {
        adjust(data,file,bytes,-bytes);
    }

    static void cancel(FileData data,String file) {
        // 未发出 PUT 的原件不会有派生。已收件的孤立对象计费到实际清理完成。
        var row=balance(data,file);
        if (row.used()==0 && row.reserved()>0) adjust(data,file,row,0,-row.reserved());
    }

    static void purge(FileData data,String file) {
        var row=balance(data,file);
        state(row.reserved()==0);
        if (row.used()>0) adjust(data,file,row,-row.used(),0);
    }

    private static Balance balance(FileData data,String file) {
        return data.db.queryForObject("""
                SELECT storage_id,tenant_id,used_bytes,reserved_bytes FROM file_catalog WHERE file_id=? FOR UPDATE
                """,(r,n)->new Balance(r.getString(1),Objects.toString(r.getString(2),""),
                r.getLong(3),r.getLong(4)),file);
    }

    static void ensureOwner(FileData data,String storage,String tenant) {
        // 已持有空间锁。先读最新版本，避免重复键异常及旧快照覆盖并发提交。
        if (data.db.queryForList("""
                SELECT quota_id FROM file_quota WHERE storage_id=? AND tenant_key=? FOR UPDATE
                """,storage,tenant).isEmpty()) {
            data.db.update("INSERT INTO file_quota VALUES(?,?,?,0,NULL,0,0,?)",
                    UUID.randomUUID().toString(),storage,tenant,data.fileClock.millis());
        }
    }

    private static void adjust(FileData data,String file,long used,long reserved) {
        adjust(data,file,balance(data,file),used,reserved);
    }

    private static void adjust(FileData data,String file,Balance row,long used,long reserved) {
        state(row.used()+used>=0 && row.reserved()+reserved>=0);
        book(data,row.storage(),row.tenant(),used,reserved);
        state(data.db.update("UPDATE file_catalog SET used_bytes=used_bytes+?,reserved_bytes=reserved_bytes+? WHERE file_id=?",
                used,reserved,file)==1);
    }

    /** 同时核对并修改空间和归属账，副本与主目录共用同一把空间锁。 */
    static void book(FileData data,String storage,String owner,long used,long reserved) {
        String status=data.db.queryForObject("SELECT status FROM file_storage WHERE storage_id=? FOR UPDATE",
                String.class,storage);
        if (reserved>0) {
            state("ACTIVE".equals(status));
            ensureOwner(data,storage,owner);
        }
        long added=used+reserved;
        long site=data.spaces.siteLimitBytes();
        // 额度收紧后仍须允许确认、释放和清理，不能把已有预留卡在中间态。
        if (data.db.update("""
                UPDATE file_storage SET used_bytes=used_bytes+?,reserved_bytes=reserved_bytes+?
                WHERE storage_id=? AND used_bytes+?>=0 AND reserved_bytes+?>=0
                AND (?<=0 OR used_bytes+reserved_bytes+?<=LEAST(COALESCE(quota_bytes,?),?))
                """,used,reserved,storage,used,reserved,added,added,site,site)!=1) {
            if (added>0) throw new FileFailure(413,"FileLimitExceeded");
            throw new FileFailure(503,"FileUnavailable");
        }
        charge(data,storage,owner,used,reserved);
    }

    private static void charge(FileData data,String storage,String owner,long used,long reserved) {
        long added=used+reserved;
        if (data.db.update("""
                UPDATE file_quota SET used_bytes=used_bytes+?,reserved_bytes=reserved_bytes+?
                WHERE storage_id=? AND tenant_key=? AND used_bytes+?>=0 AND reserved_bytes+?>=0
                AND (?<=0 OR used_bytes+reserved_bytes+?<=COALESCE(limit_bytes,?))
                """,used,reserved,storage,owner,used,reserved,added,added,data.spaces.siteLimitBytes())!=1) {
            if (added>0) throw new FileFailure(413,"FileLimitExceeded");
            throw new FileFailure(503,"FileUnavailable");
        }
    }

    /** 新建组织在绑定时才有 ID。只转移归属账，空间总量不变，也不重新占用一次空间。 */
    static void assignTenant(FileData data,String file,String tenant) {
        var row=balance(data,file);
        state(row.tenant().isEmpty() && tenant!=null && !tenant.isBlank());
        data.db.queryForObject("SELECT storage_id FROM file_storage WHERE storage_id=? FOR UPDATE",String.class,row.storage());
        ensureOwner(data,row.storage(),tenant);
        charge(data,row.storage(),tenant,row.used(),row.reserved());
        charge(data,row.storage(),row.tenant(),-row.used(),-row.reserved());
    }

    /** 日终使用单个一致性读核对两层账，不在有未决写入时猜测或改写账目。 */
    @Scheduled(cron="0 10 0 * * *",zone="UTC")
    void reconcile() {
        int mismatches=discrepancies();
        if (mismatches!=0) log.error("文件空间及归属账目不一致，需停写核对 count={}",mismatches);
    }

    int discrepancies() {
        return data.db.queryForObject("""
                SELECT COUNT(*) FROM (
                  SELECT s.storage_id FROM file_storage s LEFT JOIN (SELECT storage_id,tenant_id,used_bytes,reserved_bytes FROM file_catalog
                    UNION ALL SELECT storage_id,tenant_id,used_bytes,reserved_bytes FROM file_replica) c ON c.storage_id=s.storage_id
                  GROUP BY s.storage_id,s.used_bytes,s.reserved_bytes
                  HAVING s.used_bytes<>COALESCE(SUM(c.used_bytes),0) OR s.reserved_bytes<>COALESCE(SUM(c.reserved_bytes),0)
                  UNION ALL
                  SELECT q.storage_id FROM file_quota q LEFT JOIN (SELECT storage_id,tenant_id,used_bytes,reserved_bytes FROM file_catalog UNION ALL SELECT storage_id,tenant_id,used_bytes,reserved_bytes FROM file_replica) c
                    ON c.storage_id=q.storage_id AND COALESCE(c.tenant_id,'')=q.tenant_key
                  GROUP BY q.storage_id,q.tenant_key,q.used_bytes,q.reserved_bytes
                  HAVING q.used_bytes<>COALESCE(SUM(c.used_bytes),0) OR q.reserved_bytes<>COALESCE(SUM(c.reserved_bytes),0)
                  UNION ALL
                  SELECT c.storage_id FROM (SELECT storage_id,tenant_id FROM file_catalog UNION ALL SELECT storage_id,tenant_id FROM file_replica) c LEFT JOIN file_quota q
                    ON q.storage_id=c.storage_id AND q.tenant_key=COALESCE(c.tenant_id,'')
                    LEFT JOIN file_storage s ON s.storage_id=c.storage_id
                  WHERE q.quota_id IS NULL OR s.storage_id IS NULL
                ) differences
                """,Integer.class);
    }
}
