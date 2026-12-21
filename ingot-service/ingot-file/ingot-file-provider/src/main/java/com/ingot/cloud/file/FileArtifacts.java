package com.ingot.cloud.file;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.Semaphore;

import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.*;
import com.ingot.framework.oss.common.S3Client;
import com.ingot.framework.security.config.annotation.web.configuration.Permit;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static com.ingot.cloud.file.FileFailure.*;

/**
 * <p>内网导出专用通道。先验证受签声明和完整摘要，再向私有空间写入。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.business.enabled"},havingValue="true")
class FileArtifacts {
    private final FileData data;
    private final FileClient signer;
    private final S3Client storage;
    private final FileConfiguration.Settings settings;
    private final Semaphore writers=new Semaphore(4);

    FileArtifacts(FileData data,S3Client storage,FileConfiguration.Settings settings,
                  @Value("${ingot.file.business.iam.artifact-key}") String secret) {
        this.data=data;
        this.settings=settings;
        this.storage=storage;
        this.signer=new FileClient("iam","file",Base64.getDecoder().decode(secret),data.fileClock);
    }

    @Permit @PostMapping(FileClient.ARTIFACTS)
    Object reserve(HttpServletRequest req,@RequestBody byte[] body) throws IOException {
        input(body.length<=8192);
        access(signer.verify(proof(req),FileClient.ARTIFACTS,body,"",this::claim));
        var a=data.json.readValue(body,Artifact.class);
        long now=data.fileClock.millis(), expires=a.expiresAt().toEpochMilli();
        input(expires>now);
        String id=UUID.nameUUIDFromBytes(("iam/"+a.operationId()).getBytes(StandardCharsets.UTF_8)).toString();
        String file=UUID.randomUUID().toString();
        var actor=Artifact.actor(a.ownerKey());
        var input=new UploadInput(a.purpose(),a.taskId(),a.filename(),Artifact.TYPE,a.size(),a.sha256(),a.source());
        var grant=new Grant(a.ownerKey(),Artifact.RESOURCE,"artifact",actor.tenant(),a.size(),a.expiresAt());
        var reservation=data.tx.execute(status->{
            try {
                data.db.update("INSERT INTO file_upload VALUES(?,?,?,?,?,?,'CREATED',?,?,0)",id,file,actor.key(),
                        "iam",data.encode(input),data.encode(grant),expires,a.sha256());
            } catch (DuplicateKeyException exists) {
                var row=data.db.queryForObject("SELECT * FROM file_upload WHERE upload_id=? FOR UPDATE",data::row,id);
                state(row!=null && row.actor().equals(actor.key()) && row.input().equals(input) && row.expires()==expires
                        && Set.of("CREATED","READY","BOUND").contains(row.state()));
                return new Artifact.Reservation(row.file(),id);
            }
            data.db.update("INSERT INTO file_object VALUES(?,'STAGED',1,?,?,?,?)",file,a.ownerKey(),expires,id,now);
            GovernanceData.index(data,file,input,grant,now);
            data.db.update("INSERT INTO file_artifact VALUES(?,?,?,?)",id,a.operationId(),a.taskId(),now+60000);
            return new Artifact.Reservation(file,id);
        });
        return ok(reservation);
    }

    @Permit @PutMapping(FileClient.ARTIFACTS+"/{id}")
    Object upload(@PathVariable String id,HttpServletRequest req) throws Exception {
        String digest=req.getHeader("X-FC-Sha256");
        access(signer.verifyPut(proof(req),FileClient.ARTIFACTS+"/"+id,digest,this::claim));
        var row=data.db.queryForObject("SELECT * FROM file_upload WHERE upload_id=?",data::row,id);
        state(row!=null && Artifact.PURPOSE.equals(row.input().purpose()) && digest.equals(row.digest())
                && req.getContentLengthLong()==row.input().size() && row.expires()>data.fileClock.millis());
        if (!writers.tryAcquire()) throw unavailable();
        try {
            state(Set.of("CREATED","READY","BOUND").contains(row.state()));
            Path temp=Files.createTempFile("ingot-export-",".tmp");
            try {
                MessageDigest sha=MessageDigest.getInstance("SHA-256");
                try (var stream=new DigestInputStream(req.getInputStream(),sha);
                     var output=Files.newOutputStream(temp)) {
                    byte[] buffer=new byte[65536];
                    int read;
                    long length=0;
                    while ((read=stream.read(buffer))!=-1) {
                        length+=read;
                        input(length<=row.input().size());
                        output.write(buffer,0,read);
                    }
                    input(length==row.input().size() && digest.equals(HexFormat.of().formatHex(sha.digest())));
                }
                if ("CREATED".equals(row.state())) {
                    var writes=new OriginalWrites(data,settings,storage);
                    String writer=writes.claim(row,digest);
                    try (var stream=Files.newInputStream(temp)) {
                        storage.putObject(settings.bucket(),row.path(),stream,row.input().size(),Artifact.TYPE);
                    }
                    state(writes.confirm(id,writer));
                }
                return ok(Map.of("fileId",row.file(),"state","READY"));
            } finally { Files.deleteIfExists(temp); }
        } finally { writers.release(); }
    }

    private FileClient.Proof proof(HttpServletRequest req) {
        return new FileClient.Proof(req.getHeader("X-FC-Caller"),Long.parseLong(req.getHeader("X-FC-Time")),
                req.getHeader("X-FC-Nonce"),req.getHeader("X-FC-Signature"));
    }

    private boolean claim(String key,Long expires) {
        try { return data.db.update("INSERT INTO file_replay VALUES(?,?)",key,expires)==1; }
        catch (DuplicateKeyException replay) { return false; }
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> reject(Exception failure) {
        return ResponseEntity.status(failure instanceof FileFailure f?f.status:503).body(
                Map.of("code",failure instanceof FileFailure f?f.code:"FileUnavailable","message","导出产物未确认"));
    }

    private Object ok(Object data) { return Map.of("code","S0200","message","Success","data",data); }
}
