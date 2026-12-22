package com.ingot.cloud.file;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.FileBindings;
import com.ingot.framework.oss.common.S3Client;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpRange;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * <p>授权请求与内部取件分离。按来源合并授权并按原顺序写受限 multipart。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name="ingot.file.enabled",havingValue="true")
class FileReads {
    private final FileData data;
    private final FileSources sources;
    private final FileConfiguration.Settings settings;
    private final Transfers tickets;
    private final Thumbnails thumbnails;
    private final S3Client storage;
    static final int BATCH_SLOTS = 8;
    @Autowired(required=false)
    private FileShares shares;
    private final Semaphore buffers = new Semaphore(BATCH_SLOTS);

    /** 从准入到写出结束按每批上限计费，计入仍在等待回源的批次。 */
    @Autowired(required = false)
    void register(MeterRegistry registry) {
        registry.gauge("ingot.file.thumbnail.reserved", buffers,
                slots -> (BATCH_SLOTS - slots.availablePermits()) * Thumbnails.BUDGET);
    }

    /** 读取时固定的引用与派生对象元数据。 */
    private record Ref(Item item,FileData.Row upload,int bytes,String digest,Long expires,String storage) {
        String variant(Size size) { return ("default".equals(storage)?"":storage+":")+upload.path(size); }
    }

    private Map<String,Ref> load(List<String> ids,Size size) {
        var params=new ArrayList<Object>();
        params.add(size==null?"ORIGINAL":size.name());
        params.add(data.fileClock.millis());
        params.addAll(ids);
        String sql="""
                SELECT u.*,c.storage_id,r.ref_id,r.business_key,r.generation,o.expires_at AS deadline,c.starts_at,c.ends_at,p.settings AS rules,c.policy_id,v.bytes,v.digest AS variant_hash
                FROM file_reference r JOIN file_object o ON o.file_id=r.file_id JOIN file_upload u ON u.file_id=o.file_id
                JOIN file_catalog c ON c.file_id=o.file_id JOIN file_policy p ON p.policy_id=c.policy_id
                LEFT JOIN file_variant v ON v.file_id=o.file_id AND v.variant=? AND v.content_version=o.content_version
                AND v.encoding_version=1 WHERE o.state='ACTIVE' AND u.state='BOUND'
                AND (o.expires_at IS NULL OR o.expires_at>?) AND r.ref_id IN (
                """+String.join(",",Collections.nCopies(ids.size(),"?"))+")";
        var result=new LinkedHashMap<String,Ref>();
        data.db.query(sql,(org.springframework.jdbc.core.RowCallbackHandler)rs->{
            Long start=rs.getObject("starts_at",Long.class),end=rs.getObject("ends_at",Long.class);
            long now=data.fileClock.millis();
            if (start!=null && start>now || end!=null && end<=now) return;
            if (size!=null &&
                    !FilePolicies.contains(data.decode(rs.getString("rules"),com.fasterxml.jackson.databind.JsonNode.class).path("sizes"),size.name())) return;
            var key=data.decode(rs.getString("business_key"),Key.class);
            var row=data.row(rs,0);
            var item=new Item(rs.getString("ref_id"),row.file(),key.resource(),key.resourceTenantId(),key.targetId(),
                    key.field(),rs.getLong("generation"));
            Long deadline=rs.getObject("deadline",Long.class);
            if (end!=null && (deadline==null || end<deadline)) deadline=end;
            result.put(item.refId(),new Ref(item,row,rs.getInt("bytes"),rs.getString("variant_hash"),deadline,rs.getString("storage_id")));
        },params.toArray());
        return result;
    }

    String authorize(HttpServletRequest req,Actor actor,String action,List<String> ids,Size size) {
        boolean batch=action.equals("THUMBNAIL");
        input(ids!=null && !ids.isEmpty() && ids.size()<=50 && new HashSet<>(ids).size()==ids.size()
                && ids.stream().allMatch(i->i!=null && i.matches("[A-Za-z0-9_-]{1,36}")) && (!batch || size!=null));
        long now=data.fileClock.millis();
        String started=req.getHeader("X-FC-Started");
        long ingress=started==null?now:new java.math.BigDecimal(started).movePointRight(3).longValueExact();
        long until=batch?Math.min(now,ingress)+thumbnails.limits.batchMillis():now+15000;
        if (until<=now) throw unavailable();
        var refs=load(ids,size);
        var groups=new LinkedHashMap<FileSources.Read,List<Item>>();
        for (Ref ref:refs.values()) {
            var route=sources.reader(actor,ref.upload.source(),ref.item,action);
            if (route==null) continue;
            if (!FileSources.inDomain(actor,ref.item)) continue;
            groups.computeIfAbsent(route,k->new ArrayList<>()).add(ref.item);
        }

        var allowed=new ArrayList<Item>();
        int estimate=512+ids.size()*512;
        for (var group:groups.entrySet()) {
            if (data.fileClock.millis()>=until) throw unavailable();
            var decisions=sources.authorize(actor,group.getKey(),action,size==null?"ORIGINAL":size.name(),group.getValue(),until);
            for (Item item:group.getValue()) {
                var decision=decisions.get(item.refId());
                if (decision==null) continue;
                var ref=refs.get(item.refId());
                if (decision.until()!=null) until=Math.min(until,decision.until().toEpochMilli());
                if (ref.expires!=null) until=Math.min(until,ref.expires);
                allowed.add(item);
                if (ref.bytes>0 && ref.bytes<Thumbnails.BUDGET-32768) estimate+=ref.bytes;
            }
        }
        if (data.fileClock.millis()>=until) throw unavailable();
        if (!batch) found(!allowed.isEmpty());
        if (batch && estimate>Thumbnails.BUDGET && ids.size()>1)
            throw new FileFailure(413,"ThumbnailBatchTooLarge", (ids.size()+1)/2);
        String range=req.getHeader("Range");
        input(!batch || range==null);
        String token=tickets.issue(req,new Transfers.Command(req.getMethod(),req.getHeader("X-FC-Site"),
                FileBindings.hash(actor.key()),range,size,ids,allowed,null,0,action,until),until);
        return "/_ingot_file/read/"+token;
    }

    void stream(Transfers.Command cmd,HttpServletResponse response) throws IOException {
        tickets.requireLive(cmd);
        access(!"PUT".equals(cmd.method()));
        var refs=load(cmd.requested(),cmd.size());
        Map<String,Ref> permitted=new LinkedHashMap<>();
        long deadline=cmd.deadline();
        for (Item i:cmd.allowed()) {
            Ref ref=refs.get(i.refId());
            if (ref!=null && i.equals(ref.item)) {
                permitted.put(i.refId(),ref);
                if (ref.expires!=null) deadline=Math.min(deadline,ref.expires);
            }
        }
        cmd=cmd.limitedTo(deadline);
        tickets.requireLive(cmd);
        if ("POST".equals(cmd.method())) {
            if (!buffers.tryAcquire()) throw new FileFailure(429,"FileThrottled");
            try { batch(cmd,permitted,response); }
            finally { buffers.release(); }
            return;
        }
        Ref ref=permitted.get(cmd.requested().getFirst());
        found(ref!=null);
        if (cmd.uploadId()!=null && cmd.uploadId().startsWith("PUBLIC:")) {
            found(data.db.queryForObject("SELECT COUNT(*) FROM file_catalog WHERE file_id=? AND published=true AND publication=?",
                    Integer.class,ref.item.fileId(),Long.parseLong(cmd.uploadId().substring(7)))==1);
        }
        if (cmd.uploadId()!=null && cmd.uploadId().startsWith("SHARE:")) {
            found(shares!=null);
            cmd=cmd.limitedTo(shares.live(cmd.uploadId().substring(6),ref.item.refId()));
        }
        boolean original=cmd.size()==null;
        long length=original?ref.upload.received():ref.bytes;
        found(length>0);
        if (cmd.range()!=null) {
            try {
                var ranges=HttpRange.parseRanges(cmd.range());
                if (ranges.size()!=1 || ranges.getFirst().getRangeStart(length)>=length
                        || ranges.getFirst().getRangeEnd(length)<ranges.getFirst().getRangeStart(length))
                    throw new IllegalArgumentException();
            } catch (IllegalArgumentException bad) {
                response.setHeader("Content-Range","bytes */"+length);
                throw new FileFailure(416,"RangeNotSatisfiable");
            }
        }
        String bucket=FileMigrations.currentBucket(data,settings,ref.storage);
        String path=original?ref.upload.path():ref.upload.path(cmd.size());
        var disposition="DOWNLOAD".equals(cmd.digest()) ? ContentDisposition.attachment() : ContentDisposition.inline();
        boolean masked="MASKED".equals(cmd.uploadId());
        response.setHeader("Content-Disposition",disposition.filename(masked?"file":ref.upload.input().filename(),StandardCharsets.UTF_8).build().toString());
        if ("HEAD".equals(cmd.method())) {
            try {
                if (storage.objectLength(bucket,path)!=length) throw new IOException();
            } catch (Exception failure) { throw new FileFailure(503,"FileUnavailable"); }
            tickets.requireLive(cmd);
            response.setContentType(original?ref.upload.input().contentType():"image/png");
            if (cmd.range()!=null) {
                var range=HttpRange.parseRanges(cmd.range()).getFirst();
                long start=range.getRangeStart(length),end=range.getRangeEnd(length);
                response.setStatus(206);
                response.setHeader("Content-Range","bytes "+start+"-"+end+"/"+length);
                length=end-start+1;
            }
            response.setContentLengthLong(length);
            return;
        }
        long seconds=Math.min(15,(cmd.deadline()-data.fileClock.millis())/1000);
        found(seconds>0);
        URI url=URI.create(storage.getPresignedObjectUrl(bucket,path,(int)seconds,TimeUnit.SECONDS));
        var endpoint=URI.create(settings.endpoint());
        if (!endpoint.getAuthority().equals(url.getAuthority()) || !url.getRawPath().equals("/"+bucket+"/"+path)
                || url.getRawQuery()==null) throw new FileFailure(503,"FileUnavailable");
        tickets.requireLive(cmd);
        response.setHeader("X-Accel-Redirect","/_ingot_file/blob"+url.getRawPath()+"?"+url.getRawQuery());
    }

    private void batch(Transfers.Command cmd,Map<String,Ref> refs,HttpServletResponse res) throws IOException {
        Map<String,byte[]> parts=new LinkedHashMap<>();
        List<Map<String,Object>> entries=new ArrayList<>();
        var ids=cmd.requested();
        // 消费凭证时重新读取过派生状态，必须在回源前再次限制总字节数。
        long size = refs.values().stream().mapToLong(Ref::bytes)
                .filter(bytes -> bytes > 0 && bytes < Thumbnails.BUDGET - 32768).sum();
        if (size > Thumbnails.BUDGET) {
            throw new FileFailure(413, "ThumbnailBatchTooLarge", (ids.size() + 1) / 2);
        }
        var misses=new ArrayDeque<String>();
        var ready=new HashMap<String,byte[]>();
        for (var entry:refs.entrySet()) {
            Ref r=entry.getValue();
            if (r.bytes<=0 || r.bytes>=Thumbnails.BUDGET-32768) continue;
            var hit=thumbnails.cached(r.variant(cmd.size()));
            if (hit==null) misses.add(entry.getKey());
            else ready.put(entry.getKey(),hit);
        }
        record Completed(String id,byte[] bytes) {}
        var done=new LinkedBlockingQueue<Completed>();
        int active=0;
        while (data.fileClock.millis()<cmd.deadline() && (active>0 || !misses.isEmpty())) {
            while (active<thumbnails.limits.parallel() && !misses.isEmpty()) {
                var id=misses.remove();
                var ref=refs.get(id);
                thumbnails.read(ref.variant(cmd.size()),ref.bytes,ref.digest,cmd.deadline())
                        .whenComplete((bytes,error)->done.add(new Completed(id,bytes)));
                active++;
            }
            try {
                var item=done.poll(Math.max(0,cmd.deadline()-data.fileClock.millis()),TimeUnit.MILLISECONDS);
                if (item==null) break;
                active--;
                if (item.bytes()!=null) ready.put(item.id(),item.bytes());
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
        }
        for (String id:ids) {
            byte[] bytes=ready.get(id);
            if (bytes==null) entries.add(Map.of("refId",id,"status",refs.containsKey(id)?"TEMPORARY":"UNAVAILABLE"));
            else {
                String name="p"+entries.size();
                parts.put(name,bytes);
                entries.add(Map.of("refId",id,"status","OK","version","1","part",name,"contentType","image/png","bytes",bytes.length));
            }
        }
        String boundary=UUID.randomUUID().toString();
        // 复用已校验的缩略图字节，检查全部分片总长后才提交响应。
        var chunks = new ArrayList<byte[]>();
        chunks.add(("--"+boundary+"\r\nContent-Disposition: form-data; name=\"manifest\"\r\n\r\n"
                +data.encode(Map.of("size",cmd.size(),"items",entries))+"\r\n").getBytes(UTF_8));
        for (var part:parts.entrySet()) {
            chunks.add(("--"+boundary+"\r\nContent-Disposition: form-data; name=\""+part.getKey()
                    +"\"; filename=\"thumbnail.png\"\r\nContent-Type: image/png\r\n\r\n").getBytes(UTF_8));
            chunks.add(part.getValue());
            chunks.add("\r\n".getBytes(UTF_8));
        }
        chunks.add(("--"+boundary+"--\r\n").getBytes(UTF_8));
        tickets.requireLive(cmd);
        writeBatch(res, boundary, chunks, ids.size());
    }

    static void writeBatch(HttpServletResponse res, String boundary, List<byte[]> chunks, int count) throws IOException {
        long length = chunks.stream().mapToLong(chunk -> chunk.length).sum();
        if (length > Thumbnails.BUDGET) {
            throw new FileFailure(413, "ThumbnailBatchTooLarge", (count + 1) / 2);
        }
        res.setContentType("multipart/form-data; boundary=" + boundary);
        res.setContentLengthLong(length);
        var out = res.getOutputStream();
        for (byte[] chunk : chunks) {
            out.write(chunk);
        }
    }
}
