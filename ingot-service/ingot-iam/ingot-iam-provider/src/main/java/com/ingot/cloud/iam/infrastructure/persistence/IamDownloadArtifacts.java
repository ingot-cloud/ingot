package com.ingot.cloud.iam.infrastructure.persistence;

import java.io.IOException;
import java.net.http.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

import com.fasterxml.jackson.databind.*;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.cloud.iam.domain.download.ArtifactResolver;
import com.ingot.framework.download.*;
import com.ingot.framework.file.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * <p>只在内网传输工作簿导出产物。任务行、凭证与发件箱的最终裁决都在 IAM 本地提交。</p>
 * @author jy
 * @since 1.0.0
 */
@Service
@ConditionalOnProperty(name="ingot.file.source.enabled",havingValue="true")
public class IamDownloadArtifacts implements DownloadArtifacts,ArtifactResolver,AutoCloseable {
    private final JdbcTemplate db;
    private final DownloadTaskStore store;
    private final SourceFiles files;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final FileClient signer;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public IamDownloadArtifacts(JdbcTemplate db,DownloadTaskStore store,SourceFiles files,PlatformTransactionManager manager,
                                ObjectMapper mapper,@Value("${ingot.file.source.artifact-key}") String key) {
        this.db=db;
        this.store=store;
        this.files=files;
        this.tx=new TransactionTemplate(manager);
        this.json=mapper.copy().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        signer=new FileClient("iam","file",Base64.getDecoder().decode(key),Clock.systemUTC());
    }

    private static String owner(DownloadTaskRecord task) {
        return "TENANT/"+task.owner().tenantId()+"/"+task.owner().memberId();
    }

    @Override public void publish(DownloadTaskRecord task,DownloadFile file,Instant now) {
        String operation=db.queryForObject("SELECT operation_id FROM iam_download_task WHERE id=? AND status='RUNNING' AND task_version=2",
                String.class,task.id());
        String id=Long.toString(task.id()), owner=owner(task);
        var actor=Artifact.actor(owner);
        byte[] bytes=file.content();
        String reserved=null;
        try {
            var digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            var declaration=new Artifact(operation,task.source(),id,owner,Artifact.PURPOSE,file.filename(),bytes.length,digest,task.expiresAt());
            var payload=json.writeValueAsBytes(declaration);
            var reservation=json.treeToValue(call(FileClient.ARTIFACTS,payload,null),Artifact.Reservation.class);
            String upload=reservation.uploadId();
            if (!ImageCommand.validId(upload) || !ImageCommand.validId(reservation.fileId())) throw new IllegalStateException();
            reserved=upload;
            check(db.update("UPDATE iam_download_task SET upload_id=? WHERE id=? AND operation_id=? AND task_version=2 "
                    +"AND status='RUNNING' AND (upload_id IS NULL OR upload_id=?)",upload,task.id(),operation,upload)==1);
            var ready=call(FileClient.ARTIFACTS+"/"+upload,bytes,digest);
            check(reservation.fileId().equals(ready.path("fileId").asText()) && "READY".equals(ready.path("state").asText()));
            var bindings=files.bindings();
            check(bindings.begin(operation,actor.key(),signer.intent("POST",FileClient.ARTIFACTS,actor.key(),payload),Artifact.PURPOSE,id,upload));
            check("READY".equals(bindings.register(new Registration(operation,upload,reservation.fileId(),actor.key(),
                    owner,actor.tenant(),Artifact.PURPOSE,id,task.expiresAt(),digest))));
            tx.executeWithoutResult(status->{
                lock(task.id(),operation,2,"RUNNING");
                var event=bindings.bind(operation,1,actor,Artifact.key(owner,id),owner,Artifact.PURPOSE,id,upload,"3");
                check(store.markSucceeded(task.id(),file.filename(),Artifact.TYPE,bytes.length,event.current().refId(),Instant.now()));
            });
        } catch (IOException | java.security.NoSuchAlgorithmException | RuntimeException failure) {
            // 请求取消也只能由来源锁内裁决。成功已提交时，回查返回 BOUND，不能回滚或删对象。
            if (reserved!=null && !Thread.currentThread().isInterrupted()) {
                try {
                    byte[] body=json.writeValueAsBytes(Map.of("operationId",operation,"taskId",id));
                    call(FileClient.ARTIFACTS+"/"+reserved+"/cancel",body,null);
                } catch (IOException | RuntimeException unavailable) {
                    // File 保留预留并按原操作号异步复核。
                }
            }
            throw new IllegalStateException("文件服务未确认导出");
        }
    }

    /** 对同一尝试加锁，失败或超时的迟到请求不能覆盖已提交的结果。 */
    @Override
    public Artifact.Resolution resolve(Artifact.Probe probe) {
        return tx.execute(status->{
            var rows=db.query("SELECT status,task_version,upload_id,ref_id,expires_at FROM iam_download_task "
                    +"WHERE id=? AND operation_id=? FOR UPDATE",(rs,n)->{
                String id=rs.getString("upload_id");
                if (id!=null && !id.equals(probe.uploadId())) return Artifact.Resolution.unknown();
                String state=rs.getString("status");
                long version=rs.getLong("task_version");
                return switch (state) {
                    case "SUCCEEDED" -> new Artifact.Resolution("COMMITTED",version,rs.getString("ref_id"),1L);
                    case "EXPIRED" -> new Artifact.Resolution("EXPIRED",version,null,2L);
                    case "FAILED" -> new Artifact.Resolution("CANCELLED",version,null,null);
                    case "PENDING","RUNNING" -> new Artifact.Resolution("PENDING",version,null,null);
                    default -> Artifact.Resolution.unknown();
                };
            },Long.parseLong(probe.taskId()),probe.operationId());
            if (rows.isEmpty()) return Artifact.Resolution.unknown();
            var result=rows.getFirst();
            if ("CANCEL".equals(probe.intent()) && "PENDING".equals(result.state())) {
                check(db.update("UPDATE iam_download_task SET status='FAILED',task_version=task_version+1, "
                        +"failure_reason=?,completed_at=?,upload_id=? WHERE id=? AND operation_id=? AND task_version=? "
                        +"AND status IN ('PENDING','RUNNING')","导出已取消",LocalDateTime.now(ZoneOffset.UTC),
                        probe.uploadId(),Long.parseLong(probe.taskId()),probe.operationId(),result.taskVersion())==1);
                return new Artifact.Resolution("CANCELLED",result.taskVersion()+1,null,null);
            }
            return result;
        });
    }

    private void lock(long id,String operation,long version,String state) {
        check(Boolean.TRUE.equals(db.queryForObject("SELECT 1 FROM iam_download_task WHERE id=? AND operation_id=? "
                +"AND task_version=? AND status=? FOR UPDATE",Boolean.class,id,operation,version,state)));
    }

    @Override public void expire(DownloadTaskRecord task,Instant now) {
        if (task.expiresAt().isAfter(now)) return;
        String owner=owner(task),id=Long.toString(task.id());
        var actor=Artifact.actor(owner);
        var bindings=files.bindings();
        String expiry=UUID.randomUUID().toString();
        String operation=db.queryForObject("SELECT operation_id FROM iam_download_task WHERE id=?",String.class,task.id());
        check(bindings.begin(expiry,actor.key(),FileBindings.hash("expire/"+operation)));
        tx.executeWithoutResult(status->{
            lock(task.id(),operation,3,"SUCCEEDED");
            var event=bindings.bind(expiry,1,actor,Artifact.key(owner,id),owner,Artifact.PURPOSE,id,null,"4");
            check(event!=null && task.refId().equals(event.previousRefId()) && store.markExpired(task.id()));
        });
    }

    @Override public Set<String> confirmed(Collection<String> references) {
        if (references.isEmpty()) return Set.of();
        String marks=String.join(",",Collections.nCopies(references.size(),"?"));
        return new HashSet<>(db.queryForList("SELECT ref_id FROM fw_file_reference WHERE confirmed_generation=generation "
                +"AND ref_id IN ("+marks+")",String.class,references.toArray()));
    }

    private JsonNode call(String path,byte[] body,String digest) throws IOException {
        var proof=digest==null?signer.sign(path,body,""):signer.signPut(path,digest);
        var builder=HttpRequest.newBuilder(files.origin().resolve(path)).timeout(Duration.ofSeconds(45))
                .headers("X-FC-Caller",proof.caller(),"X-FC-Time",Long.toString(proof.timestamp()),
                        "X-FC-Nonce",proof.nonce(),"X-FC-Signature",proof.signature());
        if (digest==null) builder.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));
        else builder.headers("Content-Type","application/octet-stream","X-FC-Sha256",digest).PUT(HttpRequest.BodyPublishers.ofByteArray(body));
        try {
            var response=http.send(builder.build(),HttpResponse.BodyHandlers.ofByteArray());
            check(response.statusCode()==200);
            var result=json.readTree(response.body());
            check("S0200".equals(result.path("code").asText()));
            return result.required("data");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("传输中断");
        }
    }

    private static void check(boolean accepted) {
        if (!accepted) throw new IllegalStateException("导出任务状态冲突");
    }

    @Override public void close() { http.close(); }
}
