package com.ingot.cloud.file;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import com.ingot.framework.file.*;
import com.ingot.framework.security.config.annotation.web.configuration.Permit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import static com.ingot.cloud.file.FileFailure.*;

/**
 * <p>导出取消和恢复取决于来源锁内裁决。失联、查询不到及未完成均不能释放预留。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.business.enabled"},havingValue="true")
class FileArtifactChecks implements AutoCloseable {
    private final FileData data;
    private final URI uri;
    private final FileClient resolver, caller;
    private final HttpClient http;

    FileArtifactChecks(FileData data,URI origin,String artifactKey,String key) {
        this(data,origin,artifactKey,key,null);
    }

    @org.springframework.beans.factory.annotation.Autowired

    FileArtifactChecks(FileData data,@Value("${ingot.file.business.iam.origin}") URI origin,
            @Value("${ingot.file.business.iam.artifact-key}") String artifactKey,
            @Value("${ingot.file.business.iam.resolve-key}") String key,
            @org.springframework.lang.Nullable com.ingot.framework.security.file.FileIsolation.Transport transport) {
        var builder=HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).followRedirects(HttpClient.Redirect.NEVER);
        if (transport!=null) {
            if (!"https".equals(origin.getScheme())) throw new IllegalArgumentException("文件来源必须使用 HTTPS");
            builder.sslContext(transport.ssl());
        }
        http=builder.build();
        this.data=data;
        uri=origin.resolve(Artifact.RESOLVE);
        resolver=new FileClient("file","iam",Base64.getDecoder().decode(key),data.fileClock);
        caller=new FileClient("iam","file",Base64.getDecoder().decode(artifactKey),data.fileClock);
    }

    @Permit @PostMapping(FileClient.ARTIFACTS+"/{id}/cancel")
    Object cancel(@PathVariable String id,@RequestHeader("X-FC-Caller") String sender,
            @RequestHeader("X-FC-Time") long time,@RequestHeader("X-FC-Nonce") String nonce,
            @RequestHeader("X-FC-Signature") String signature,@RequestBody byte[] body) throws java.io.IOException {
        input(body.length<=2048 && ImageCommand.validId(id));
        var proof=new FileClient.Proof(sender,time,nonce,signature);
        access(caller.verify(proof,FileClient.ARTIFACTS+"/"+id+"/cancel",body,"",this::claim));
        var p=data.json.readTree(body);
        var probe=new Artifact.Probe(p.required("operationId").asText(),p.required("taskId").asText(),id,"CANCEL");
        found(data.db.queryForObject("SELECT COUNT(*) FROM file_artifact WHERE upload_id=? AND operation_id=? AND task_id=?",
                Integer.class,id,probe.operationId(),probe.taskId())==1);
        return Map.of("code","S0200","message","Success","data",Map.of("state",check(probe),"uploadId",id));
    }

    @Scheduled(fixedDelay=30000)
    void reconcile() {
        long now=data.fileClock.millis();
        var probes=data.db.query("SELECT a.*,u.expires_at FROM file_artifact a JOIN file_upload u USING(upload_id) "
                +"WHERE a.next_check<=? AND u.state IN ('CREATED','READY') ORDER BY a.next_check LIMIT 16",
                (r,n)->new Artifact.Probe(r.getString("operation_id"),r.getString("task_id"),r.getString("upload_id"),
                        r.getLong("expires_at")<=now?"EXPIRE":"QUERY"),now);
        for (var probe:probes) {
            if (data.db.update("UPDATE file_artifact SET next_check=? WHERE upload_id=? AND next_check<=?",
                    now+60000,probe.uploadId(),now)==1) check(probe);
        }
    }

    String check(Artifact.Probe probe) {
        try {
            byte[] body=data.json.writeValueAsBytes(probe);
            var proof=resolver.sign(Artifact.RESOLVE,body,"");
            var req=HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).headers("Content-Type","application/json",
                    "X-FC-Caller",proof.caller(),"X-FC-Time",Long.toString(proof.timestamp()),
                    "X-FC-Nonce",proof.nonce(),"X-FC-Signature",proof.signature())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            var response=com.ingot.framework.commons.model.bff.FileWork.send(http,req,1500);
            if (response.statusCode()!=200) return "UNKNOWN";
            var reply=data.json.readTree(response.body());
            if (!"S0200".equals(reply.path("code").asText())) return "UNKNOWN";
            return resolve(probe, data.json.treeToValue(reply.required("data"),Artifact.Resolution.class));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "UNKNOWN";
        } catch (java.io.IOException | RuntimeException unavailable) { return "UNKNOWN"; }
    }

    String resolve(Artifact.Probe probe,Artifact.Resolution result) {
        if ("COMMITTED".equals(result.state()) && ImageCommand.validId(result.refId())) return "BOUND";
        if (!"CANCELLED".equals(result.state()) || result.taskVersion()==null) return "UNKNOWN";
        return data.tx.execute(status->{
            String id=probe.uploadId();
            String state=data.db.queryForObject("SELECT u.state FROM file_upload u JOIN file_artifact a USING(upload_id) "
                    +"WHERE a.upload_id=? AND a.operation_id=? AND a.task_id=? FOR UPDATE",String.class,
                    id,probe.operationId(),probe.taskId());
            if ("BOUND".equals(state)) return "BOUND";
            if ("CANCELLED".equals(state)) return state;
            state(data.db.update("UPDATE file_upload SET state='CANCELLED' WHERE upload_id=? AND state IN ('READY','CREATED')",id)==1);
            if (!data.db.queryForList("SELECT writer_id FROM file_put WHERE upload_id=? FOR UPDATE",id).isEmpty())
                return "CANCELLED";
            FileCapacity.cancel(data,data.db.queryForObject("SELECT file_id FROM file_upload WHERE upload_id=?",String.class,id));
            state(data.db.update("UPDATE file_object SET state='ORPHAN',reservation=NULL WHERE reservation=? AND state='STAGED'",id)==1);
            data.db.update("""
                    UPDATE file_catalog SET revision=revision+1,orphan_at=?,updated_at=?
                    WHERE file_id=(SELECT file_id FROM file_upload WHERE upload_id=?)
                    """,data.fileClock.millis(),data.fileClock.millis(),id);
            return "CANCELLED";
        });
    }

    private boolean claim(String key,Long expiry) {
        try { return data.db.update("INSERT INTO file_replay VALUES(?,?)",key,expiry)==1; }
        catch (DuplicateKeyException duplicate) { return false; }
    }

    @ExceptionHandler(FileFailure.class)
    ResponseEntity<?> reject(FileFailure error) {
        return ResponseEntity.status(error.status).body(Map.of("code",error.code,"message","取消未确认"));
    }

    @Override public void close() { http.close(); }
}
