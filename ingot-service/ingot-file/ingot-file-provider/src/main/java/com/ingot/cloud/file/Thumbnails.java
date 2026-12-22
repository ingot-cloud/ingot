package com.ingot.cloud.file;

import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import javax.imageio.ImageIO;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Policy;
import com.ingot.cloud.file.api.FileProtocol.Size;
import com.ingot.framework.oss.common.S3Client;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.FunctionCounter;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

/**
 * <p>隔离派生任务、回源和缓存。只接受已通过本次授权的内容键。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
@ConditionalOnProperty(name="ingot.file.enabled",havingValue="true")
class Thumbnails {
    static final int BUDGET=2*1024*1024;
    private final FileConfiguration.Settings settings;
    private final FileData data;
    private final S3Client storage;
    final FileConfiguration.Limits limits;
    private final ThumbnailOrigin origin;
    private final Cache<String,byte[]> cache;
    private final Policy.Eviction<String, byte[]> eviction;
    private final long cacheBudget;
    private final ThreadPoolExecutor reads;
    private final LongAdder originalGets=new LongAdder(),generated=new LongAdder(),generationFailures=new LongAdder();
    private final LongAdder gets=new LongAdder(),hits=new LongAdder(),failures=new LongAdder();

    Thumbnails(FileConfiguration.Settings settings,FileData data,S3Client storage,FileConfiguration.Limits limits,ThumbnailOrigin origin) {
        this.settings=settings;
        this.data=data;
        this.storage=storage;
        this.limits=limits;
        this.origin=origin;
        cacheBudget = limits.cacheMiB() * 1024L * 1024;
        cache = Caffeine.newBuilder().maximumWeight(cacheBudget).executor(Runnable::run)
                .weigher((String key,byte[] value)->value.length).expireAfterAccess(Duration.ofMinutes(10)).build();
        eviction = cache.policy().eviction().orElseThrow();
        reads=new ThreadPoolExecutor(limits.threads(),limits.threads(),0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(limits.queue()));
    }
    /** 指标不按主体、文件或对象路径分组，避免泄露内容并控制标签数量。 */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void register(MeterRegistry registry) {
        FunctionCounter.builder("ingot.file.thumbnail.original.gets",originalGets,LongAdder::doubleValue).register(registry);
        FunctionCounter.builder("ingot.file.thumbnail.generated",generated,LongAdder::doubleValue).register(registry);
        FunctionCounter.builder("ingot.file.thumbnail.generation.failures",generationFailures,LongAdder::doubleValue).register(registry);
        FunctionCounter.builder("ingot.file.thumbnail.gets",gets,LongAdder::doubleValue).register(registry);
        FunctionCounter.builder("ingot.file.thumbnail.hits",hits,LongAdder::doubleValue).register(registry);
        FunctionCounter.builder("ingot.file.thumbnail.failures",failures,LongAdder::doubleValue).register(registry);
        registry.gauge("ingot.file.thumbnail.active",reads,ThreadPoolExecutor::getActiveCount);
        registry.gauge("ingot.file.thumbnail.queued",reads,r->r.getQueue().size());
        registry.gauge("ingot.file.thumbnail.inflight",flights,Map::size);
        registry.gauge("ingot.file.thumbnail.cached",cache,Cache::estimatedSize);
        registry.gauge("ingot.file.thumbnail.weight", this, Thumbnails::cacheBytes);
    }

    Map<String,Number> metrics() {
        return Map.of("gets",gets.sum(),"hits",hits.sum(),"failures",failures.sum(),"active",reads.getActiveCount(),
                "queued",reads.getQueue().size(),"inflight",flights.size(),"cached",cache.estimatedSize());
    }
    void evict() { cache.invalidateAll(); }

    private final ThreadPoolExecutor generation=new ThreadPoolExecutor(2,2,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8));
    private final ConcurrentMap<String,CompletableFuture<byte[]>> flights=new ConcurrentHashMap<>();

    @PreDestroy void close() { generation.shutdownNow(); reads.shutdownNow(); cache.invalidateAll(); }

    void generate(FileData.Row row,byte[] original) {
        long now=data.fileClock.millis(), until=now+120000;
        if (data.db.update("UPDATE file_image_job SET next_run=? WHERE file_id=? AND next_run<=?",until,row.file(),now)!=1) return;
        try {
            generation.execute(()->{
                byte[] bytes=original;
                for (Size size:Size.values()) {
                    long lease=claim(row,size,until);
                    if (lease==0) continue;
                    try {
                        if (bytes==null) bytes=original(row);
                        derive(row,size,bytes,lease);
                        generated.increment();
                    } catch (Exception failure) {
                        data.db.update("UPDATE file_variant SET lease_until=0 WHERE file_id=? AND variant=? AND lease_until=? AND bytes=0",
                                row.file(),size.name(),lease);
                        failed(row.file(),until);
                        return;
                    }
                }
                int ready=data.db.queryForObject("SELECT COUNT(*) FROM file_variant WHERE file_id=? AND content_version=1 AND encoding_version=1 AND bytes>0",
                        Integer.class,row.file());
                if (ready!=Size.values().length) failed(row.file(),until);
                else data.db.update("DELETE FROM file_image_job WHERE file_id=? AND next_run=?",row.file(),until);
            });
        } catch (RejectedExecutionException overloaded) {
            failed(row.file(),until);
            // 派生队列满，读取时仅返回 TEMPORARY，不把原图发给缩略图请求。
        }
    }

    private void failed(String file,long until) {
        generationFailures.increment();
        int count=data.db.queryForObject("SELECT COALESCE(MAX(failures),0) FROM file_image_job WHERE file_id=?",Integer.class,file);
        long next=data.fileClock.millis()+(30000L<<Math.min(count,6));
        data.db.update("UPDATE file_image_job SET failures=failures+1,next_run=? WHERE file_id=? AND next_run=?",next,file,until);
    }

    /** 队列溢出或节点重启后按库内租约补派，每轮限制数量，避免积压挤占上传。 */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=30000)
    void recover() {
        reconcileVariants();
        if (generation.getQueue().remainingCapacity()<4) return;
        var rows=data.db.query("""
                SELECT u.* FROM file_image_job j JOIN file_upload u ON j.file_id=u.file_id JOIN file_object o ON o.file_id=u.file_id
                WHERE u.state IN ('READY','BOUND') AND o.state IN ('STAGED','ACTIVE')
                  AND (u.state='BOUND' OR u.expires_at>?)
                  AND j.next_run<=?
                ORDER BY j.next_run,j.file_id LIMIT 4
                """,data::row,data.fileClock.millis(),data.fileClock.millis());
        for (var row:rows) generate(row,null);
    }

    private byte[] original(FileData.Row row) throws Exception {
        originalGets.increment();
        try (var in=storage.getObject(settings.bucket(),row.path())) {
            byte[] bytes=in.readNBytes(5*1024*1024+1);
            if (bytes.length!=row.received() || !HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(bytes)).equals(row.digest())) throw new IOException();
            return bytes;
        }
    }

    // 清理和派生领取串行化。旧工作者不得在任务撤销或转交后创建新的派生对象。
    private long claim(FileData.Row row,Size size,long until) {
        return data.tx.execute(tx->{
            var jobs=data.db.queryForList("SELECT next_run FROM file_image_job WHERE file_id=? FOR UPDATE",
                    Long.class,row.file());
            if (jobs.isEmpty() || jobs.getFirst()!=until || until<=data.fileClock.millis()) return 0L;
            return claimVariant(row,size);
        });
    }

    private long claimVariant(FileData.Row row,Size size) {
        long lease=data.fileClock.millis()+60000;
        try {
            data.db.update("INSERT INTO file_variant VALUES(?,1,?,1,0,NULL,?)",row.file(),size.name(),lease);
        } catch (DuplicateKeyException known) {
            if (data.db.update("UPDATE file_variant SET lease_until=? WHERE file_id=? AND variant=? AND bytes=0 AND lease_until<?",
                    lease,row.file(),size.name(),data.fileClock.millis())!=1) return 0;
        }
        return lease;
    }

    private void derive(FileData.Row row,Size size,byte[] original,long lease) throws Exception {
        BufferedImage image=ImageIO.read(new ByteArrayInputStream(original));
        double scale=Math.min(1,(double)size.pixels()/Math.max(image.getWidth(),image.getHeight()));
        int w=Math.max(1,(int)(image.getWidth()*scale)), h=Math.max(1,(int)(image.getHeight()*scale));
        var target=new BufferedImage(w,h,BufferedImage.TYPE_INT_ARGB);
        var graphics=target.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(image,0,0,w,h,null);
        } finally { graphics.dispose(); }
        var buf=new ByteArrayOutputStream();
        ImageIO.write(target,"png",buf);
        byte[] bytes=buf.toByteArray();
        String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        data.tx.executeWithoutResult(tx->{
            FileFailure.state(!data.db.queryForList("""
                    SELECT file_id FROM file_object WHERE file_id=? AND state IN ('STAGED','ACTIVE') FOR UPDATE
                    """,row.file()).isEmpty());
            FileFailure.state(!data.db.queryForList("""
                    SELECT file_id FROM file_variant WHERE file_id=? AND variant=? AND bytes=0 AND lease_until=?
                    AND lease_until>? FOR UPDATE
                    """,row.file(),size.name(),lease,data.fileClock.millis()).isEmpty());
            FileCapacity.reserve(data,row.file(),bytes.length);
            data.db.update("INSERT INTO file_variant_put VALUES(?,?,?,?,?)",
                    row.file(),size.name(),digest,bytes.length,data.fileClock.millis()+120000);
        });
        storage.putObject(settings.bucket(),row.path(size),new ByteArrayInputStream(bytes),bytes.length,"image/png");
        confirmVariant(row,size,digest,bytes);
    }

    private void confirmVariant(FileData.Row row,Size size,String digest,byte[] bytes) {
        boolean saved=data.tx.execute(tx->{
            if (data.db.update("DELETE FROM file_variant_put WHERE file_id=? AND variant=? AND digest=?",
                    row.file(),size.name(),digest)!=1) return false;
            FileCapacity.confirm(data,row.file(),bytes.length);
            FileFailure.state(data.db.update("UPDATE file_variant SET bytes=?,digest=?,lease_until=0 WHERE file_id=? AND variant=? AND bytes=0",
                    bytes.length,digest,row.file(),size.name())==1);
            return true;
        });
        if (saved) remember(row.path(size),bytes);
    }

    /** 每个规格只允许一次物理写。旧租约失效不代表存储已停止接收。 */
    private void reconcileVariants() {
        record Pending(FileData.Row row,Size size,String digest,int length) {}
        long now=data.fileClock.millis();
        var due=data.db.query("""
                SELECT u.*,p.variant,p.digest AS checksum,p.bytes FROM file_variant_put p
                JOIN file_upload u ON u.file_id=p.file_id WHERE p.next_check<=? ORDER BY p.next_check LIMIT 4
                """,(r,n)->new Pending(data.row(r,n),Size.valueOf(r.getString("variant")),r.getString("checksum"),r.getInt("bytes")),now);
        for (var p:due) {
            if (data.db.update("UPDATE file_variant_put SET next_check=? WHERE file_id=? AND variant=? AND next_check<=?",
                    now+120000,p.row.file(),p.size.name(),now)!=1) continue;
            try (var in=storage.getObject(settings.bucket(),p.row.path(p.size))) {
                byte[] bytes=in.readNBytes(p.length+1);
                if (bytes.length==p.length && p.digest.equals(HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(bytes)))) confirmVariant(p.row,p.size,p.digest,bytes);
            } catch (Exception unknown) {
                generationFailures.increment();
            }
        }
    }


    long cacheBytes() {
        return eviction.weightedSize().orElseThrow();
    }

    /** 同步结算上次写入，按淘汰策略先腾出空间。锁内不做回源、转码或响应写出。 */
    synchronized void remember(String path, byte[] value) {
        if (value.length > cacheBudget || cache.getIfPresent(path) != null) {
            return;
        }
        long remaining = cacheBudget - value.length;
        if (cacheBytes() > remaining) {
            eviction.setMaximum(remaining);
            eviction.setMaximum(cacheBudget);
        }
        cache.put(path, value);
        cache.cleanUp();
    }

    byte[] cached(String path) {
        var value=cache.getIfPresent(path);
        if (value!=null) hits.increment();
        return value;
    }

    /** 同实例同键只发一次对象 GET。排队也占用时间，不启动过期工作。 */
    CompletableFuture<byte[]> read(String path,int bytes,String digest,long deadline) {
        var mine=new CompletableFuture<byte[]>();
        var active=flights.putIfAbsent(path,mine);
        if (active!=null) return active.copy();
        var hit=cached(path);
        if (hit!=null) {
            mine.complete(hit);
            flights.remove(path,mine);
            return mine;
        }
        try {
            reads.execute(()->{
                try {
                    long remaining=deadline-data.fileClock.millis();
                    if (remaining<=0) { mine.complete(null); return; }
                    gets.increment();
                    long timeout=Math.min(limits.getMillis(),remaining);
                    int split=path.indexOf(':');
                    byte[] value=split<0?origin.get(path,bytes,timeout):origin.get(
                            FileMigrations.currentBucket(data,settings,path.substring(0,split)),path.substring(split+1),bytes,timeout);
                    if (value.length!=bytes || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)).equals(digest))
                        throw new IOException("派生图校验失败");
                    remember(path, value);
                    mine.complete(value);
                } catch (Exception failure) {
                    failures.increment();
                    mine.complete(null);
                } finally { flights.remove(path,mine); }
            });
        } catch (RejectedExecutionException full) {
            flights.remove(path,mine);
            mine.complete(null);
            throw new FileFailure(429,"FileThrottled");
        }
        return mine.copy();
    }
}
