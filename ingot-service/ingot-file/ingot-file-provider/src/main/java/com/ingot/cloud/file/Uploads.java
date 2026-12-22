package com.ingot.cloud.file;

import java.util.concurrent.Semaphore;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.FileBindings;
import com.ingot.framework.oss.common.S3Client;
import com.ingot.framework.oss.upload.ImageUploadInput;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;

/**
 * <p>单流上传状态机。隔离内容经过摘要与图像解码双校验后才允许来源登记。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name="ingot.file.enabled", havingValue="true")
class Uploads {
    private static final int MAX=5*1024*1024;
    private static final int DOCUMENT_MAX=64*1024*1024;
    private static final Set<String> TYPES=Set.of("image/png","image/jpeg","image/webp");
    private final FileSources sources;
    private final FileData data;
    private final FileConfiguration.Settings settings;
    private final S3Client storage;
    private final Transfers tickets;
    private final Thumbnails thumbnails;

    private final Semaphore validators=new Semaphore(2);
    // 本机堆上限与跨副本预留分开检查，避免失联期间超出本机预算。
    private final Semaphore memory=new Semaphore(128);
    private int reserve(long bytes) {
        int count=Math.toIntExact((bytes+1048575L)/1048576L);
        if (count<=0 || !memory.tryAcquire(count)) throw new FileFailure(429,"FileThrottled");
        return count;
    }

    private OriginalWrites writes() { return new OriginalWrites(data,settings,storage); }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=30000)
    void reconcileWrites() { writes().reconcile(); }

    Object list(Actor actor,Map<String,String> q) {
        found(data.spaces.multipartEnabled());
        access("PLATFORM".equals(actor.domain()));
        var route=sources.route(com.ingot.cloud.file.api.FileManagement.UPLOAD);
        if (!(route.provider() instanceof LocalFiles local)) throw unavailable();
        var auth=local.requireUpload(actor);
        var result=new MultipartUploads(data).list(actor,q);
        access(auth.until().isAfter(data.fileClock.instant()));
        return result;
    }

    Object detail(FileData.Row row) {
        return data.tx.execute(tx->{
            var current=data.db.queryForObject("SELECT * FROM file_upload WHERE upload_id=?",data::row,row.id());
            return new MultipartUploads(data).detail(current);
        });
    }

    Object create(Actor actor,String request,UploadInput input) {
        boolean multi=input!=null && MultipartUploads.multi(input);
        if (multi) {
            found(data.spaces.multipartEnabled());
            input(com.ingot.cloud.file.api.FileManagement.UPLOAD.equals(input.purpose())
                    && (GovernanceData.PDF.equals(input.contentType()) || GovernanceData.XLSX.equals(input.contentType()))
                    && input.sha256()!=null && input.size()>0 && input.size()<=10000L*MultipartUploads.SIZE);
        }
        input(input!=null && input.purpose()!=null && input.filename()!=null && !input.filename().isBlank()
                && input.filename().length()<=200 && input.filename().chars().noneMatch(Character::isISOControl)
                && !input.filename().contains("/") && !input.filename().contains("\\")
                && input.size()>0 && (multi || input.mode()==null || input.mode().equals("SINGLE"))
                && (input.sha256()==null || input.sha256().matches("[a-f0-9]{64}")));
        boolean local=com.ingot.cloud.file.api.FileManagement.UPLOAD.equals(input.purpose());
        input(local || input.policyId()==null);
        if (input.contentType()==null || !(local?GovernanceData.MEDIA:TYPES).contains(input.contentType())) throw new FileFailure(415,"FileTypeRejected");
        Grant grant=sources.check(actor,input);
        var template=FilePolicies.find(data,GovernanceData.policy(input,grant),false);
        long limit=Math.min(Math.min(multi?Integer.MAX_VALUE:TYPES.contains(input.contentType())?MAX:DOCUMENT_MAX,grant.maxBytes()),
                template.settings().path("maxBytes").asLong());
        if (!FilePolicies.contains(template.settings().path("allowedTypes"),input.contentType())) throw new FileFailure(415,"FileTypeRejected");
        if (input.size()>limit) throw new FileFailure(413,"FileLimitExceeded");
        String id=UUID.randomUUID().toString();
        return data.tx.execute(s->data.write(request,actor,id,"create:"+data.encode(input),work->{
            long now=data.fileClock.millis();
            // 单据可以跨请求续传。每次准入都重新授权，不能把这次许可当作续传凭证。
            access(grant.expiresAt().toEpochMilli()>now);
            long expires=now+(multi?template.settings().path("multipartTtlSeconds").asLong(86400)
                    :template.settings().get("uploadTtlSeconds").asLong())*1000;
            String file=UUID.randomUUID().toString();
            var bounded=new Grant(grant.ownerKey(),grant.resource(),grant.field(),grant.resourceTenantId(),limit,null);
            data.db.update("INSERT INTO file_upload VALUES(?,?,?,?,?,?,'CREATED',?,NULL,0)",id,file,actor.key(),
                    sources.route(input.purpose()).provider().source(),data.encode(input),data.encode(bounded),expires);
            data.db.update("INSERT INTO file_object VALUES(?,'STAGED',1,?,NULL,?,?)",file,grant.ownerKey(),id,now);
            GovernanceData.index(data,file,input,bounded,now);
            if (multi) {
                new MultipartUploads(data).register(actor,id,now);
                return detail(data.get(id,actor));
            }
            return data.get(id,actor).view();
        }));
    }

    private FileData.Row authorize(Actor actor,String id) {
        return checked(actor,id).row();
    }

    private record Checked(FileData.Row row,long until) {}

    private Checked checked(Actor actor,String id) {
        var row=data.get(id,actor);
        var grant=sources.check(actor,row.input());
        access(grant.ownerKey().equals(row.grant().ownerKey()) && grant.maxBytes()>=row.input().size()
                && Objects.equals(grant.resourceTenantId(),row.grant().resourceTenantId()));
        access(sources.route(row.input().purpose()).provider().source().equals(row.source()));
        return new Checked(row,Math.min(row.expires(),grant.expiresAt().toEpochMilli()));
    }

    FileData.Row lookup(Actor actor,String id) {
        var row=authorize(actor,id);
        checkExpiry(row);
        if (MultipartUploads.multi(row.input()) && !data.spaces.multipartEnabled()) return row;
        data.resume(actor,id,null,work->run(actor,work));
        return data.get(id,actor);
    }

    private void checkExpiry(FileData.Row row) {
        if (!"BOUND".equals(row.state()) && row.expires()<=data.fileClock.millis()) {
            String current=resolve(row,"EXPIRE");
            // 绑定事件仍在途，不把已过期的本地 READY 当作可再次使用的凭证。
            if ("BOUND".equals(current)) throw unavailable();
            if (!Set.of("EXPIRED","CANCELLED").contains(current)) throw unavailable();
            throw new FileFailure(410,"UploadExpired");
        }
    }

    Map<String,Object> operation(Actor actor,String request) {
        var entry=data.pending(request,actor);
        found(!"manage".equals(entry.kind()));
        var row=authorize(actor,entry.uploadId());
        if ("PENDING".equals(data.operation(request,actor).get("state"))) {
            if (row.expires()<=data.fileClock.millis() && !"BOUND".equals(row.state())) {
                String current=resolve(row,"EXPIRE");
                if ("EXPIRED".equals(current) || "CANCELLED".equals(current)) {
                    if ("CANCELLED".equals(current) && "cancel".equals(entry.kind())) {
                        data.resume(actor,row.id(),entry.key(),work->run(actor,work));
                    } else {
                        data.db.update("UPDATE file_operation SET state='FAILED',active_key=NULL,error_code='UploadExpired',lease_version=lease_version+1,changed_at=? WHERE request_id=? AND state='PENDING' AND lease_until<=?",
                                data.fileClock.millis(),entry.key(),data.fileClock.millis());
                    }
                }
            } else if (!MultipartUploads.multi(row.input()) || data.spaces.multipartEnabled() || "cancel".equals(entry.kind())) {
                data.resume(actor,row.id(),entry.key(),work->run(actor,work));
            }
        }
        return data.operation(request,actor);
    }

    private String resolve(FileData.Row row,String intent) {
        String state=FileSources.call(()->sources.route(row.input().purpose()).provider().resolve(row.id(),row.id(),intent));
        if ("EXPIRED".equals(state)||"CANCELLED".equals(state)) writes().terminate(row,state);
        return state;
    }

    Object cancel(Actor actor,String request,String id) {
        checkExpiry(authorize(actor,id));
        return data.write(request,actor,id,"cancel:"+id,work->run(actor,work));
    }

    private Object run(Actor actor,FileData.Work work) {
        var row=data.get(work.uploadId(),actor);
        if ("cancel".equals(work.kind())) {
            if (MultipartUploads.multi(row.input())) {
                return data.tx.execute(t->{
                    String current=data.db.queryForObject("SELECT state FROM file_upload WHERE upload_id=? FOR UPDATE",String.class,row.id());
                    state(Set.of("CREATED","CANCELLED").contains(current));
                    writes().terminate(row,"CANCELLED");
                    return Map.of("uploadId",row.id(),"state","CANCELLED");
                });
            }
            state(!"BOUND".equals(row.state()));
            String result=resolve(row,"CANCEL");
            if ("BOUND".equals(result)) throw new FileFailure(409,"FileStateConflict");
            if (!"CANCELLED".equals(result)) throw unavailable();
            return Map.of("uploadId",row.id(),"state",result);
        }
        state("complete".equals(work.kind()));
        if (!validators.tryAcquire()) throw new FileFailure(429,"FileThrottled");
        boolean multi=MultipartUploads.multi(row.input());
        long budget=multi?2L*MultipartUploads.SIZE:row.input().size();
        try (var lease=tickets.validation(row.id(),budget)) {
            int held=reserve(budget);
            try { return multi?finishParts(actor,row,work,lease):finish(actor,row,work,lease); }
            finally { memory.release(held); }
        }
        finally { validators.release(); }
    }

    String check(Actor actor,HttpServletRequest req) {
        tickets.verify(req);
        String id=req.getHeader("X-FC-Upload"), hash=req.getHeader("In-File-Sha256");
        String part=req.getHeader("X-FC-Part");
        var approval=checked(actor,id);
        var row=approval.row();
        checkExpiry(row);
        if (MultipartUploads.multi(row.input())) {
            found(data.spaces.multipartEnabled());
            input(part!=null && part.matches("[1-9][0-9]{0,4}") && "PUT".equals(req.getHeader("X-FC-Method"))
                    && hash!=null && hash.matches("[0-9a-f]{64}") && row.input().contentType().equals(req.getHeader("X-FC-Type")));
            int no=Integer.parseInt(part),length=MultipartUploads.length(row.input(),no);
            input(Integer.toString(length).equals(req.getHeader("X-FC-Length")));
            state("CREATED".equals(row.state()));
            state(data.db.queryForList("SELECT digest FROM file_upload_part WHERE upload_id=? AND part_no=? AND digest<>?",id,no,hash).isEmpty());
            var template=FilePolicies.find(data,MultipartUploads.policyId(row.input()),false);
            state(template.accepts(row.input().contentType(),row.input().size()));
            return tickets.issue(req,new Transfers.Command("PUT",req.getHeader("X-FC-Site"),FileBindings.hash(actor.key()),
                null,null,List.of(part),null,id,length,hash,approval.until()),approval.until());
        }
        input(part==null);
        input("PUT".equals(req.getHeader("X-FC-Method")) && hash!=null && hash.matches("[0-9a-f]{64}")
                && row.input().contentType().equals(req.getHeader("X-FC-Type"))
                && Long.toString(row.input().size()).equals(req.getHeader("X-FC-Length")));
        state(Set.of("CREATED","RECEIVED").contains(row.state()) && (row.digest()==null||row.digest().equals(hash))
                && (row.input().sha256()==null || row.input().sha256().equals(hash)));
        return tickets.issue(req,new Transfers.Command("PUT",req.getHeader("X-FC-Site"),FileBindings.hash(actor.key()),
                null,null,null,null,id,row.input().size(),hash,approval.until()),approval.until());
    }

    Object receive(Transfers.Lease lease,HttpServletRequest req) throws Exception {
        var cmd=lease.command;
        input("PUT".equals(cmd.method()) && cmd.length()==req.getContentLengthLong() && cmd.length()<=DOCUMENT_MAX
                && cmd.digest().equals(req.getHeader("In-File-Sha256")));
        var row=data.db.queryForObject("SELECT * FROM file_upload WHERE upload_id=?",data::row,cmd.uploadId());
        state(row!=null && FileBindings.hash(row.actor()).equals(cmd.principal()) && row.expires()>data.fileClock.millis());
        input(row.input().contentType().equals(req.getContentType()));
        int held=reserve(cmd.length());
        try { tickets.requireLive(cmd); return write(lease,req,row); }
        finally { memory.release(held); }
    }

    private static byte[] readExact(InputStream stream,long length) throws java.io.IOException {
        byte[] bytes=new byte[Math.toIntExact(length)];
        input(stream.readNBytes(bytes,0,bytes.length)==bytes.length && stream.read()==-1);
        return bytes;
    }

    private Object write(Transfers.Lease lease,HttpServletRequest req,FileData.Row row) throws Exception {
        var cmd=lease.command;
        InputStream in=req.getInputStream();
        byte[] bytes=new byte[Math.toIntExact(cmd.length())];
        for (int pos=0;pos<bytes.length;) {
            lease.check();
            int n=in.read(bytes,pos,Math.min(65536,bytes.length-pos));
            input(n>0);
            pos+=n;
        }
        input(in.read()==-1);
        lease.check();
        input(bytes.length==cmd.length() && cmd.digest().equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))));
        if (MultipartUploads.multi(row.input())) {
            state(cmd.requested()!=null && cmd.requested().size()==1);
            return new MultipartUploads(data).save(row,Integer.parseInt(cmd.requested().getFirst()),bytes,cmd.digest());
        }
        if (!"RECEIVED".equals(row.state()) || !cmd.digest().equals(row.digest())) {
            lease.check();
            writes().write(row,cmd.digest(),bytes);
        }
        return Map.of("uploadId",row.id(),"state","RECEIVED","sha256",cmd.digest(),"size",bytes.length);
    }

    Object completeRequest(Actor actor,String request,String id,ObjectNode body) {
        if (!body.has("parts")) {
            GovernanceData.keys(body,"sha256");
            input(!body.has("sha256") || body.path("sha256").isTextual());
            return complete(actor,request,id,body.path("sha256").textValue());
        }
        found(data.spaces.multipartEnabled());
        var row=authorize(actor,id);
        checkExpiry(row);
        state(MultipartUploads.multi(row.input()) && "CREATED".equals(row.state()));
        new MultipartUploads(data).validate(row,body);
        return data.write(request,actor,id,"complete:"+id+":"+GovernanceData.canonical(data,body),work->run(actor,work));
    }

    Object complete(Actor actor,String request,String id,String hash) {
        var row=authorize(actor,id);
        checkExpiry(row);
        input(!MultipartUploads.multi(row.input()) && (hash==null || hash.equals(row.digest())));
        return data.write(request,actor,id,"complete:"+id+":"+hash,work->run(actor,work));
    }

    private Object finishParts(Actor actor,FileData.Row row,FileData.Work work,Transfers.Lease lease) {
        found(data.spaces.multipartEnabled());
        var multi=new MultipartUploads(data);
        if ("BOUND".equals(row.state())) return multi.detail(row);
        String id=row.id();
        var in=row.input();
        state(FilePolicies.find(data,MultipartUploads.policyId(in),false).accepts(in.contentType(),in.size()));
        if ("START".equals(work.phase())) {
            data.stage(work,"VALIDATE",()->state(data.db.update("""
                    UPDATE file_upload SET state='VALIDATING' WHERE upload_id=? AND state='CREATED'
                    AND received=? AND expires_at>?
                    """,id,in.size(),data.fileClock.millis())==1));
        }
        if (!"RECEIVED".equals(row.state()) && !"REGISTER".equals(work.phase())) {
            if (!data.db.queryForList("SELECT writer_id FROM file_put WHERE upload_id=?",id).isEmpty())
                throw new FileFailure(503,"FileUnavailable");
            try {
                try (var stream=multi.stream(row,lease)) { MultipartUploads.verify(stream,row); }
                if (GovernanceData.XLSX.equals(in.contentType())) LocalFiles.workbook(multi.stream(row,lease));
            } catch (FileFailure rejected) {
                if (rejected.status<500) data.stage(work,"VALIDATE",()->writes().terminate(row,"FAILED"));
                throw rejected;
            } catch (Exception error) { throw new FileFailure(503,"FileUnavailable"); }
            lease.check();
            authorize(actor,id);
            String writer=writes().claim(row,in.sha256());
            try (var stream=multi.stream(row,lease)) {
                storage.putObject(settings.bucket(),row.path(),stream,in.size(),in.contentType());
                state(writes().confirm(id,writer));
            } catch (Exception unavailable) { throw new FileFailure(503,"FileUnavailable"); }
        }
        if (!"REGISTER".equals(work.phase())) {
            try (var stream=storage.getObject(settings.bucket(),row.path())) {
                MultipartUploads.verify(stream,row);
            } catch (Exception unavailable) { throw new FileFailure(503,"FileUnavailable"); }
            data.stage(work,"REGISTER",()->state(data.db.update(
                    "UPDATE file_upload SET state='VALIDATING' WHERE upload_id=? AND state='RECEIVED' AND expires_at>?",
                    id,data.fileClock.millis())==1));
        }
        lease.check();
        var g=row.grant();
        var registration=new Registration(id,id,row.file(),actor.key(),g.ownerKey(),null,in.purpose(),
                null,Instant.ofEpochMilli(row.expires()),in.sha256());
        state("BOUND".equals(FileSources.call(()->sources.route(in.purpose()).provider().register(actor,registration))));
        return multi.detail(data.get(id,actor));
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000)
    void expireParts() {
        long now=data.fileClock.millis();
        var rows=data.db.query("""
                SELECT u.* FROM file_multipart m JOIN file_upload u ON u.upload_id=m.upload_id
                WHERE u.expires_at<=? AND u.state IN ('CREATED','VALIDATING','RECEIVED')
                AND NOT EXISTS (SELECT 1 FROM file_operation p WHERE p.upload_id=u.upload_id AND p.state='PENDING' AND p.lease_until>?)
                ORDER BY u.expires_at LIMIT 32
                """,data::row,now,now);
        for (var row:rows) writes().terminate(row,"EXPIRED");
    }

    private Upload finish(Actor actor,FileData.Row row,FileData.Work work,Transfers.Lease lease) {
        lease.check();
        String id=row.id();
        if ("START".equals(work.phase())) {
            state("RECEIVED".equals(row.state()));
            state(FilePolicies.find(data,GovernanceData.policy(row.input(),row.grant()),false)
                    .accepts(row.input().contentType(),row.received()));
            data.stage(work,"VALIDATE",()->state(data.db.update(
                    "UPDATE file_upload SET state='VALIDATING' WHERE upload_id=? AND state='RECEIVED'",id)==1));
        } else if ("REGISTER".equals(work.phase())) {
            if (Set.of("READY","BOUND").contains(row.state())) return row.view();
            state("VALIDATING".equals(row.state()));
            String current=resolve(row,"QUERY");
            if (Set.of("READY","BOUND").contains(current)) return confirm(actor,work);
            if (Set.of("EXPIRED","CANCELLED").contains(current)) throw new FileFailure(409,"FileStateConflict");
            if (!"UNKNOWN".equals(current)) throw unavailable();
        } else state("VALIDATING".equals(row.state()));

        byte[] bytes=null;
        if (!"REGISTER".equals(work.phase())) {
            bytes=validate(row,work);
            lease.check();
            data.stage(work,"REGISTER",()->{
                state("VALIDATING".equals(data.db.queryForObject(
                        "SELECT state FROM file_upload WHERE upload_id=? FOR UPDATE",String.class,id)));
                // 注册前登记补偿，确保来源先提交、回执丢失或进程重启都可恢复。
                if (TYPES.contains(row.input().contentType())) data.db.update("INSERT INTO file_image_job VALUES(?,?,0)",row.file(),data.fileClock.millis());
            });
        }
        var g=row.grant();
        var registration=new Registration(id,id,row.file(),actor.key(),g.ownerKey(),g.resourceTenantId(),
                row.input().purpose(),row.input().targetId(),Instant.ofEpochMilli(row.expires()),row.digest());
        var source=sources.route(row.input().purpose()).provider();
        String result=FileSources.call(()->source.register(actor,registration));
        if (Set.of("CANCELLED","EXPIRED").contains(result)) throw new FileFailure(409,"FileStateConflict");
        if (!Set.of("READY","BOUND").contains(result)) throw unavailable();
        var confirmed=confirm(actor,work);
        if (bytes!=null && TYPES.contains(row.input().contentType())) thumbnails.generate(row,bytes);
        return confirmed;
    }

    private Upload confirm(Actor actor,FileData.Work work) {
        String id=work.uploadId();
        data.stage(work,"REGISTER",()->{
            data.db.update("UPDATE file_upload SET state='READY' WHERE upload_id=? AND state='VALIDATING' AND expires_at>?",
                    id,data.fileClock.millis());
            state(Set.of("READY","BOUND").contains(data.get(id,actor).state()));
        });
        return data.get(id,actor).view();
    }

    private byte[] validate(FileData.Row row,FileData.Work work) {
        try (InputStream in=storage.getObject(settings.bucket(),row.path())) {
            byte[] bytes=readExact(in,row.received());
            input(bytes.length==row.received() && row.digest().equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))));
            if (!TYPES.contains(row.input().contentType())) {
                LocalFiles.document(bytes,row.input().contentType());
                return null;
            }
            var image=ImageUploadInput.read(new ByteArrayInputStream(bytes));
            input(("image/"+image.extension()).equals(row.input().contentType()));
            return bytes;
        } catch (com.ingot.framework.commons.error.BizException | FileFailure bad) {
            data.stage(work,"VALIDATE",()->writes().terminate(row,"FAILED"));
            throw new FileFailure(415,"FileTypeRejected");
        } catch (Exception ex) {
            throw new FileFailure(503,"FileUnavailable");
        }
    }
}
