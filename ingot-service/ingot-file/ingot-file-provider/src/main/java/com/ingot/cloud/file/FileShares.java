package com.ingot.cloud.file;

import java.security.SecureRandom;
import java.util.*;
import java.util.function.Supplier;

import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.cloud.file.ManagementGate.Rights;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.FileBindings;
import com.ingot.framework.security.config.annotation.web.configuration.Permit;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.*;

import static com.ingot.cloud.file.FileController.*;
import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.GovernanceData.*;
import static com.ingot.cloud.file.api.FileManagement.*;

/**
 * <p>仅为平台独立文件的唯一自有引用签发。明文只通过首次响应交付，取件按当前授权和签发代次复核。</p>
 * @author jy
 * @since 1.0.0
 */
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.business.enabled","ingot.file.management-enabled"},havingValue="true")
class FileShares {
    private final FileConfiguration.Identity identity;
    private final FileData data;
    private final FileDirectory directory;
    private final ManagementGate gate;
    private final ShareAuthority authority;
    private final Transfers tickets;
    private final SecureRandom random=new SecureRandom();
    private static final String ROOT="/v1/shares/{id}";
    private static final String STATE="""
            CASE WHEN s.revoked_at IS NOT NULL THEN 'REVOKED' WHEN s.expires_at<=:now THEN 'EXPIRED'
            ELSE 'ACTIVE' END
            """;

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> error(Exception error,HttpServletResponse response) { return failure(error,response); }

    private Map<String,Object> view(Rights auth,Map<String,Object> row) {
        var result=new LinkedHashMap<String,Object>();
        result.put("id",row.get("share_id"));
        result.put("version",row.get("revision").toString());
        result.put("fileId",row.get("file_id"));
        result.put("refId",row.get("ref_id"));
        result.put("createdAt",iso((long)row.get("created_at")));
        result.put("expiresAt",iso((long)row.get("expires_at")));
        String status=row.get("revoked_at")!=null?"REVOKED":(long)row.get("expires_at")<=data.fileClock.millis()?"EXPIRED":"ACTIVE";
        result.put("state",status);
        boolean revoke="ACTIVE".equals(status) && (auth.permits("revoke",null) || auth.actor().key().equals(row.get("creator_key")));
        result.put("operations",revoke?List.of(code(SHARE,"revoke")):List.of());
        return result;
    }

    private Map<String,Object> share(String id,boolean lock) {
        var rows=data.db.queryForList("SELECT * FROM file_share WHERE share_id=?"+(lock?" FOR UPDATE":""),id);
        found(rows.size()==1);
        return rows.getFirst();
    }

    @GetMapping(ROOT)
    Object own(@PathVariable String id) {
        var actor=identity.current();
        var auth=gate.check(actor,SHARE);
        auth.require("read",null);
        var row=share(id,false);
        found(actor.key().equals(row.get("creator_key")));
        access(auth.until().isAfter(data.fileClock.instant()));
        return ok(view(auth,row));
    }

    @GetMapping("/v1/platform/shares")
    Object list(@RequestParam Map<String,String> q) {
        var auth=gate.check(identity.current(),SHARE);
        auth.require("read",null);
        input(Set.of("page","pageSize","fileId","tenantId","state","from","to").containsAll(q.keySet()));
        var page=new Page(q);
        var args=new HashMap<String,Object>();
        args.put("now",data.fileClock.millis());
        var sql=new StringBuilder(" FROM file_share s WHERE s.created_at<=:now");
        FileDirectory.window(q,sql,args,"s.created_at");
        if (q.containsKey("tenantId")) {
            input(q.get("tenantId").matches("[1-9][0-9]{0,18}"));
            auth.require("read",q.get("tenantId"));
            // 当前只有平台自有文件支持分享。
            return ok(page.result(List.of(),0));
        }
        if (q.containsKey("fileId")) {
            input(q.get("fileId").matches("[a-zA-Z0-9_-]{1,36}"));
            sql.append(" AND s.file_id=:file");
            args.put("file",q.get("fileId"));
        }
        if (q.containsKey("state")) {
            input(Set.of("ACTIVE","REVOKED","EXPIRED").contains(q.get("state")));
            sql.append(" AND ").append(STATE).append("=:filter");
            args.put("filter",q.get("state"));
        }
        var db=new NamedParameterJdbcTemplate(data.db);
        return data.tx.execute(tx->{
            long total=db.queryForObject("SELECT COUNT(*)"+sql,args,Long.class);
            var rows=db.queryForList("SELECT s.*"+sql+" ORDER BY s.created_at DESC,s.share_id DESC LIMIT "+page.size()
                    +" OFFSET "+page.start(),args);
            access(auth.until().isAfter(data.fileClock.instant()));
            return ok(page.result(rows.stream().map(row->view(auth,row)).toList(),total));
        });
    }

    private Object write(Rights auth,String request,String op,String target,String value,Supplier<Object> action) {
        var actor=auth.actor();
        String key=FileData.storageKey(actor,request),intent="manage:share:"+op+":"+target+":"+value;
        var result=data.tx.execute(tx->{
            try {
                data.db.update("INSERT INTO file_governance_request VALUES(?,?,?,?)",key,SHARE,op,data.encode(List.of(target)));
            } catch (DuplicateKeyException duplicate) {
                String prior=data.db.queryForObject("SELECT intent_digest FROM file_operation WHERE request_id=? FOR UPDATE",String.class,key);
                throw new FileFailure(409,FileBindings.hash(actor.key()+":"+intent).equals(prior)?"FileStateConflict":"IdempotencyConflict");
            }
            return data.write(request,actor,request,intent,work->{
                var point=tx.createSavepoint();
                try {
                    var dataOut=action.get();
                    access(auth.until().isAfter(data.fileClock.instant()));
                    return dataOut;
                } catch (FileFailure f) {
                    if (f.status>=500 || f.status==429) throw f;
                    tx.rollbackToSavepoint(point);
                    return f;
                } finally { tx.releaseSavepoint(point); }
            });
        });
        if (result instanceof FileFailure failure) throw failure;
        return result;
    }

    /** 仅在 JSON 序列化时交付首次路径。Spring MVC 调试日志会直接格式化整个响应对象。 */
    private record SharePath(@JsonValue String value) {
        @Override public String toString() { return "SharePath[redacted]"; }
    }

    @PostMapping("/v1/references/{ref}/shares")
    ResponseEntity<?> create(@PathVariable String ref,@RequestHeader("Idempotency-Key") String request,
                             @RequestBody ObjectNode body) {
        found(data.spaces.sharingEnabled());
        keys(body,"expiresAt","reason");
        String reason=reason(body);
        long end=time(text(body,"expiresAt"));
        var actor=identity.current();
        var auth=gate.check(actor,SHARE);
        auth.require("create",null);
        input(ref.matches("[a-f0-9-]{36}"));
        var objects=gate.check(actor,OBJECT);
        for (var action:List.of("detail","references","download")) objects.require(action,null);
        var proof=authority.check(actor.account(),actor.member());
        access(proof.allowed());
        var result=write(auth,request,"create",ref,canonical(data,body),()->{
            var links=data.db.queryForList("SELECT file_id,generation FROM file_reference WHERE ref_id=? AND source_id='file' FOR UPDATE",ref);
            found(links.size()==1);
            var link=links.getFirst();
            var row=directory.get(new FileDirectory.Filter("u.source_id='file'",Map.of()),(String)link.get("file_id"),true);
            long now=data.fileClock.millis();
            access(objects.until().toEpochMilli()>now && time(proof.until())>now && row.usable("download",objects,now)
                    && row.local() && row.links()==1 && "SHARED".equals(row.override()) && "SHARED".equals(row.accessMode(now))
                    && ATTACHMENT.equals(row.policy().purpose()));
            input(end>now && end<=now+row.policy().settings().path("shareMaxSeconds").asLong()*1000
                    && (row.until()==null || end<=row.until()));
            byte[] secret=new byte[32];
            random.nextBytes(secret);
            String token=Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
            String id=UUID.randomUUID().toString();
            data.db.update("INSERT INTO file_share VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,NULL)",
                    id,proof.version(),FileBindings.hash(token),actor.key(),actor.account(),actor.member(),ref,row.id(),row.version(),
                    row.policy().id(),row.policy().version(),link.get("generation"),now,end);
            audit(data,request,actor.member(),row.id(),"SHARE_CREATE","COMMITTED",reason);
            return Map.of("share",view(auth,share(id,false)),"path",new SharePath("/files/v1/shared/"+token));
        });
        return ResponseEntity.ok().header("Cache-Control","private, no-store").header("Referrer-Policy","no-referrer")
                .body(Map.of("code","S0200","message","Success","data",result));
    }

    @DeleteMapping(ROOT)
    Object revoke(@PathVariable String id,@RequestHeader("If-Match") String match,
                  @RequestHeader("Idempotency-Key") String request,HttpServletRequest req) {
        input(req.getContentLengthLong()<=0 && req.getHeader("Transfer-Encoding")==null && match.matches("\"[1-9][0-9]{0,18}\""));
        var actor=identity.current();
        var auth=gate.check(actor,SHARE);
        auth.require("read",null);
        boolean own=actor.key().equals(share(id,false).get("creator_key"));
        if (!own) auth.require("revoke",null);
        return ok(write(auth,request,own?"read":"revoke",id,match,()->{
            var row=share(id,true);
            revision(match.equals("\""+row.get("revision")+"\""));
            state(row.get("revoked_at")==null);
            invalidate(data,id);
            audit(data,request,actor.member(),(String)row.get("file_id"),"SHARE_REVOKE","COMMITTED",null);
            return view(auth,share(id,false));
        }));
    }

    static void revokeFile(FileData data,String file) {
        data.db.update("UPDATE file_share SET token_hash=NULL,revoked_at=?,revision=revision+1 WHERE file_id=? AND revoked_at IS NULL",
                data.fileClock.millis(),file);
    }

    private static void invalidate(FileData d,String id) {
        d.db.update("UPDATE file_share SET token_hash=NULL,revoked_at=?,revision=revision+1 WHERE share_id=? AND revoked_at IS NULL",
                d.fileClock.millis(),id);
    }

    /** 取件和一次性许可消费均在线复验，权限不明时不对分享作永久裁决。 */
    long live(String id,String ref) {
        found(data.spaces.sharingEnabled());
        var s=share(id,false);
        found(s.get("revoked_at")==null && ref.equals(s.get("ref_id")));
        long expires=(long)s.get("expires_at");
        if (expires<=data.fileClock.millis()) throw new FileFailure(410,"ShareExpired");
        var proof=authority.check((String)s.get("account_id"),(String)s.get("member_id"));
        if (!proof.allowed() || !proof.version().equals(s.get("authority_version"))) {
            invalidate(data,id);
            found(false);
        }
        long now=data.fileClock.millis();
        var rows=data.db.queryForList("""
                SELECT c.ends_at,o.expires_at FROM file_share s
                JOIN file_reference r ON r.file_id=s.file_id AND r.ref_id=s.ref_id AND r.generation=s.generation
                JOIN file_object o ON o.file_id=s.file_id JOIN file_catalog c ON c.file_id=s.file_id
                JOIN file_policy p ON p.policy_id=c.policy_id AND s.policy_id=p.policy_id AND p.revision=s.policy_version
                WHERE s.share_id=? AND s.revoked_at IS NULL AND s.expires_at>? AND c.revision=s.file_version
                  AND r.source_id='file' AND c.tenant_id IS NULL AND c.resource_code=? AND o.state='ACTIVE'
                  AND c.access_mode='SHARED' AND p.purpose='BUSINESS_ATTACHMENT' AND p.access_limit='SHARED'
                  AND (c.starts_at IS NULL OR c.starts_at<=?) AND (c.ends_at IS NULL OR c.ends_at>?)
                  AND (o.expires_at IS NULL OR o.expires_at>?)
                """,id,now,RESOURCE,now,now,now);
        found(rows.size()==1);
        long deadline=Math.min(expires,time(proof.until()));
        if (deadline<=now) throw unavailable();
        return deadline;
    }

    @Permit
    @GetMapping(FileEntry.SHARED)
    ResponseEntity<Void> download(@RequestHeader("X-FC-Share") String token,HttpServletRequest req) {
        found(data.spaces.sharingEnabled() && token.matches("[a-zA-Z0-9_-]{43}") && "GET".equals(req.getMethod()));
        tickets.verify(req);
        var rows=data.db.queryForList("SELECT share_id,ref_id,file_id,generation FROM file_share WHERE token_hash=?",FileBindings.hash(token));
        found(rows.size()==1);
        var row=rows.getFirst();
        String id=(String)row.get("share_id"),ref=(String)row.get("ref_id"),file=(String)row.get("file_id");
        long until=live(id,ref);
        var item=new Item(ref,file,RESOURCE,null,file,"content",(long)row.get("generation"));
        var cmd=new Transfers.Command("GET",req.getHeader("X-FC-Site"),"shared",req.getHeader("Range"),null,
                List.of(ref),List.of(item),"SHARE:"+id,0,"DOWNLOAD",until);
        return data.tx.execute(tx->{
            String ticket=tickets.issue(req,cmd,until);
            audit(data,req.getHeader("X-FC-Request"),"anonymous",file,"SHARE_DOWNLOAD","AUTHORIZED",null);
            return redirect("/_ingot_file/read/"+ticket);
        });
    }
}
