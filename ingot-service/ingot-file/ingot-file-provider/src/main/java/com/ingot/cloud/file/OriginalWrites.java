package com.ingot.cloud.file;

import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;

import com.ingot.framework.oss.common.S3Client;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;

import static com.ingot.cloud.file.FileFailure.state;

/**
 * <p>单流 PUT。先锁上传行再操作写入记录，绝不在事务中等待对象存储。
 * 在途或结果未知时，取消只关闭上传，不交出预留。每个原件只有一次物理写入。</p>
 */
@Slf4j
@RequiredArgsConstructor
final class OriginalWrites {
    private static final long LEASE_MS=120_000;
    private final FileData data;
    private final FileConfiguration.Settings settings;
    private final S3Client storage;

    void write(FileData.Row row,String digest,byte[] bytes) throws Exception {
        String writer=claim(row,digest);
        storage.putObject(settings.bucket(),row.path(),new ByteArrayInputStream(bytes),bytes.length,row.input().contentType());
        state(confirm(row.id(),writer));
    }

    String claim(FileData.Row row,String digest) {
        // 未发起 PUT 时尚无不确定写入。检查后即使桶被移除，也必须按未知写入保护。
        boolean exists;
        try {
            exists=storage.bucketExists(settings.bucket());
        } catch (RuntimeException unavailable) {
            throw new FileFailure(503,"FileUnavailable");
        }
        if (!exists) throw new FileFailure(503,"FileUnavailable");
        String writer=UUID.randomUUID().toString();
        data.tx.executeWithoutResult(tx->{
            long now=data.fileClock.millis();
            state(data.db.update("""
                    UPDATE file_upload SET digest=? WHERE upload_id=? AND state=? AND expires_at>?
                    AND (digest IS NULL OR digest=?)
                    """,digest,row.id(),MultipartUploads.multi(row.input())?"VALIDATING":"CREATED",now,digest)==1);
            try {
                data.db.update("INSERT INTO file_put VALUES(?,?,?,0)",row.id(),writer,now+LEASE_MS);
            } catch (DuplicateKeyException busy) {
                throw new FileFailure(409,"FileStateConflict");
            }
        });
        return writer;
    }

    void terminate(FileData.Row row,String terminal) {
        data.tx.executeWithoutResult(tx->{
            if (data.db.update("UPDATE file_upload SET state=? WHERE upload_id=? AND state<>'BOUND'",terminal,row.id())==1
                    && data.db.queryForList("SELECT writer_id FROM file_put WHERE upload_id=? FOR UPDATE",row.id()).isEmpty())
                release(row);
        });
    }

    private void release(FileData.Row row) {
        if (data.db.update("UPDATE file_object SET reservation=NULL,state='ORPHAN' WHERE file_id=? AND state='STAGED' AND reservation=?",
                row.file(),row.id())!=1) return;
        if (MultipartUploads.multi(row.input())) MultipartUploads.discard(data,row.id());
        FileCapacity.cancel(data,row.file());
        data.db.update("DELETE FROM file_image_job WHERE file_id=?",row.file());
        data.db.update("UPDATE file_catalog SET revision=revision+1,orphan_at=?,updated_at=? WHERE file_id=?",
                data.fileClock.millis(),data.fileClock.millis(),row.file());

    }

    boolean confirm(String id,String writer) {
        return Boolean.TRUE.equals(data.tx.execute(tx->{
            var row=data.db.queryForObject("SELECT * FROM file_upload WHERE upload_id=? FOR UPDATE",data::row,id);
            if (data.db.update("DELETE FROM file_put WHERE upload_id=? AND writer_id=?",id,writer)==1) {
                FileCapacity.confirm(data,row.file(),row.input().size());
                if ("CANCELLED".equals(row.state()) || "EXPIRED".equals(row.state())) {
                    release(row);
                    return false;
                }
                String next=com.ingot.framework.file.Artifact.PURPOSE.equals(row.input().purpose())?"READY":"RECEIVED";
                state(data.db.update("UPDATE file_upload SET state=?,received=? WHERE upload_id=? AND state=?",
                        next,row.input().size(),id,MultipartUploads.multi(row.input())?"VALIDATING":"CREATED")==1);
            } else if (!java.util.Set.of("RECEIVED","READY","BOUND").contains(row.state())) return false;
            return row.expires()>data.fileClock.millis();
        }));
    }

    /** 原写入者失联时以完整长度与摘要为依据。读不到对象不能推断 PUT 没有在途。 */
    void reconcile() {
        long now=data.fileClock.millis();
        record Pending(FileData.Row upload,String writer,int attempts) {}
        var due=data.db.query("""
                SELECT u.*,p.writer_id,p.attempts FROM file_put p JOIN file_upload u ON p.upload_id=u.upload_id
                WHERE p.next_check<=? ORDER BY p.next_check LIMIT 4
                """,(r,n)->new Pending(data.row(r,n),r.getString("writer_id"),r.getInt("attempts")),now);
        for (var item:due) {
            var row=item.upload();
            if (data.db.update("UPDATE file_put SET next_check=?,attempts=attempts+1 WHERE upload_id=? AND writer_id=? AND next_check<=?",
                    now+(LEASE_MS<<Math.min(item.attempts(),5)),row.id(),item.writer(),now)!=1) continue;
            try (var in=storage.getObject(settings.bucket(),row.path())) {
                var digest=MessageDigest.getInstance("SHA-256");
                byte[] bytes=new byte[65536];
                long total=0;
                for (int n;total<=row.input().size() && (n=in.read(bytes))!=-1;total+=n) digest.update(bytes,0,n);
                if (total==row.input().size() && row.digest().equals(HexFormat.of().formatHex(digest.digest()))) {
                    confirm(row.id(),item.writer());
                    continue;
                }
            } catch (Exception unavailable) {
                // 超时、缺失和不匹配都不能据以解锁。
            }
            log.error("原件写入未确认，保留预留 upload={} attempts={}",row.id(),item.attempts()+1);
        }
    }
}
