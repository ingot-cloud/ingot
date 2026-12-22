package com.ingot.cloud.file;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.FileBindings;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * <p>一次性传输许可，跨实例竞争消费；数据库中仅保留随机串的摘要。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name="ingot.file.enabled", havingValue="true")
class Transfers {
    private final FileData data;
    private final FileConfiguration.Settings settings;

    /** 授权时固定读取版本、原始请求和允许项。 */
    record Command(String method, String site, String principal, String range, Size size,
                   List<String> requested, List<Item> allowed, String uploadId, long length, String digest,long deadline) {
        Command limitedTo(long end) {
            return end>=deadline?this:new Command(method,site,principal,range,size,requested,allowed,uploadId,length,digest,end);
        }
    }

    void verify(HttpServletRequest req) {
        String key=req.getHeader("X-FC-Edge");
        FileFailure.access(key!=null && MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8),
                settings.edgeSecret().getBytes(StandardCharsets.UTF_8)));
        FileFailure.access(req.getHeader("X-FC-Request")!=null && req.getHeader("X-FC-Site")!=null);
    }

    String issue(HttpServletRequest req,Command command,long deadline) {
        verify(req);
        long expiry=Math.min(Math.min(command.deadline(),deadline),data.fileClock.millis()+15000);
        if (req.getAttribute(FileEntry.UNTIL) instanceof java.time.Instant until)
            expiry=Math.min(expiry,until.toEpochMilli());
        command=command.limitedTo(expiry);
        if (expiry<=data.fileClock.millis()) throw FileFailure.unavailable();
        String token=UUID.randomUUID().toString();
        String hash=FileBindings.hash(token);
        Command issued=command;
        Runnable insert=()->{
            requireLive(issued);
            data.db.update("INSERT INTO file_ticket VALUES(?,?,?,?,?)", hash,
                req.getHeader("X-FC-Request"),issued.method(),data.encode(issued),issued.deadline());
        };
        if ("PUT".equals(issued.method())) {
            data.tx.executeWithoutResult(tx->{
                reserve(hash,issued.uploadId(),issued.length(),issued.deadline(),issued.requested()!=null);
                insert.run();
            });
        } else insert.run();
        return token;
    }

    private static final long LEASE_MS=120_000;
    // 独立心跳，避免原件补偿或派生任务阻塞续租。最多八个活跃任务。
    private final ScheduledThreadPoolExecutor heartbeats=new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("file-put-lease").factory());
    { heartbeats.setRemoveOnCancelPolicy(true); }

    @jakarta.annotation.PreDestroy
    void stopHeartbeats() { heartbeats.shutdownNow(); }

    private record Slot(int id, String upload, int units, long end) {}

    private void reserve(String hash,String upload,long bytes,long until,boolean multipart) {
        var slots=data.db.query("SELECT * FROM file_put_slot ORDER BY slot_id FOR UPDATE",
                (rs,n)->new Slot(rs.getInt("slot_id"),rs.getString("upload_id"),rs.getInt("units"),rs.getLong("expires_at")));
        long now=data.fileClock.millis();
        int units=Math.toIntExact((bytes+1048575L)/1048576L);
        int used=0, free=-1, concurrent=0;
        for (var slot:slots) {
            if (slot.end()<=now) free=slot.id();
            else {
                if (upload.equals(slot.upload()) && ++concurrent>=(multipart?2:1)) throw new FileFailure(429,"FileThrottled");
                used+=slot.units();
            }
        }
        if (units<1 || used+units>128 || free<0) throw new FileFailure(429,"FileThrottled");
        if (until<=now || data.db.update("""
                UPDATE file_put_slot SET token_hash=?,upload_id=?,units=?,expires_at=? WHERE slot_id=?
                """,hash,upload,units,until,free)!=1) throw FileFailure.unavailable();
    }

    void release(String token) {
        data.db.update("UPDATE file_put_slot SET token_hash=NULL,upload_id=NULL,units=0,expires_at=0 WHERE token_hash=?",
                FileBindings.hash(token));
    }

    /** 共享内存预算还覆盖校验。只在活跃阶段持有，独立于上传单的持久写入保护。 */
    Lease validation(String upload,long bytes) {
        String token=UUID.randomUUID().toString();
        long until=data.fileClock.millis()+LEASE_MS;
        data.tx.executeWithoutResult(tx->reserve(FileBindings.hash(token),upload,bytes,until,false));
        return start(token,null,until);
    }

    Lease receiving(HttpServletRequest req,String token) {
        Command cmd=consume(req,token);
        FileFailure.found("PUT".equals(cmd.method()));
        return start(token,cmd,0);
    }

    private Lease start(String token,Command cmd,long until) {
        try {
            Lease lease=new Lease(token,cmd,until);
            if (cmd!=null) lease.renew();
            lease.check();
            lease.task=heartbeats.scheduleWithFixedDelay(lease::renew,30,30,TimeUnit.SECONDS);
            return lease;
        } catch (RuntimeException failure) {
            release(token);
            throw failure;
        }
    }

    final class Lease implements AutoCloseable {
        private final String token;
        final Command command;
        private volatile long until;
        private volatile boolean lost;
        private ScheduledFuture<?> task;

        private Lease(String token,Command cmd,long end) {
            this.token=token;
            this.command=cmd;
            this.until=end;
        }

        void renew() {
            if (lost) return;
            long now=data.fileClock.millis();
            // 绝不复活过期代次。即使原线程在超时后才恢复，也不能续租或释放后继者。
            try {
                if (data.db.update("UPDATE file_put_slot SET expires_at=? WHERE token_hash=? AND expires_at>?",
                        now+LEASE_MS,FileBindings.hash(token),now)==1) until=now+LEASE_MS;
                else lost=true;
            } catch (RuntimeException unavailable) { lost=true; }
        }

        void check() {
            if (lost || until<=data.fileClock.millis()) throw FileFailure.unavailable();
        }

        @Override public void close() {
            lost=true;
            task.cancel(false);
            release(token);
        }
    }

    Command consume(HttpServletRequest req,String token) {
        verify(req);
        String hash=FileBindings.hash(token);
        Command cmd=data.tx.execute(s->{
            var rows=data.db.query("""
                    SELECT command_json,expires_at FROM file_ticket WHERE token_hash=? AND request_id=? FOR UPDATE
                    """,(rs,n)->rs.getLong(2)>data.fileClock.millis()
                            ?data.decode(rs.getString(1),Command.class):null,hash,req.getHeader("X-FC-Request"));
            if (rows.isEmpty() || data.db.update("DELETE FROM file_ticket WHERE token_hash=?",hash)!=1) return null;
            var value=rows.getFirst();
            if (value==null) {
                release(token);
                return null;
            }
            if ("PUT".equals(value.method())) {
                long now=data.fileClock.millis();
                if (data.db.update("UPDATE file_put_slot SET expires_at=? WHERE token_hash=? AND expires_at>?",
                        now+LEASE_MS,hash,now)!=1) {
                    release(token);
                    return null;
                }
            }
            return value;
        });
        // 未命中可能是重复消费。只有本事务实际删除票据后才拥有归还权。
        FileFailure.found(cmd!=null);
        try {
            FileFailure.found(cmd.site().equals(req.getHeader("X-FC-Site"))
                    && cmd.method().equals(req.getHeader("X-FC-Method"))
                    && (!"PUT".equals(cmd.method()) || "PUT".equals(req.getMethod()))
                    && java.util.Objects.equals(cmd.range(),req.getHeader("Range")));
            requireLive(cmd);
            return cmd;
        } catch (RuntimeException rejected) {
            if ("PUT".equals(cmd.method())) release(token);
            throw rejected;
        }
    }

    void requireLive(Command cmd) {
        FileFailure.found(cmd.deadline()>data.fileClock.millis());
    }

    @Scheduled(fixedDelay=60000)
    void expire() {
        data.db.update("DELETE FROM file_ticket WHERE expires_at<=?",data.fileClock.millis());
        data.db.update("UPDATE file_put_slot SET token_hash=NULL,upload_id=NULL,units=0,expires_at=0 WHERE expires_at>0 AND expires_at<=?",data.fileClock.millis());
        data.db.update("DELETE FROM file_replay WHERE expires_at<=?",data.fileClock.millis());
    }
}
