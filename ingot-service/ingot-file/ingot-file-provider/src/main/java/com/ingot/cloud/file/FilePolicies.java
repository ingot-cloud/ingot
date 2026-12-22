package com.ingot.cloud.file;

import java.time.*;
import java.util.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.framework.file.FileBindings;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.GovernanceData.*;
import static com.ingot.cloud.file.api.FileManagement.*;

/**
 * <p>模板写入绑定预览、主体、当前范围和草稿。模板行锁串行化新绑定和影响复算。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name="ingot.file.enabled",havingValue="true")
class FilePolicies {
    private final FileData data;
    static final Set<String> PURPOSES=Set.of("MEMBER_AVATAR","TENANT_LOGO","APPLICATION_ICON","IMPORT_FILE","EXPORT_FILE",ATTACHMENT,PUBLIC);
    static final List<String> SIZES=List.of("SMALL","MEDIUM","LARGE");
    /** 已存储的模板版本和所属用途的不可突破限制。 */
    record Template(String id,String purpose,long version,ObjectNode settings) {
        boolean local() { return ATTACHMENT.equals(purpose) || PUBLIC.equals(purpose); }
        boolean workbook() { return purpose.equals("EXPORT_FILE") || purpose.equals("IMPORT_FILE"); }
        Set<String> types() {
            if (local()) return MEDIA;
            return workbook()?Set.of(XLSX):Set.of("image/jpeg","image/png","image/webp");
        }
        List<String> modes() { return PUBLIC.equals(purpose)?List.of("PRIVATE","PUBLIC"):
                ATTACHMENT.equals(purpose)?List.of("PRIVATE","SHARED"):List.of("PRIVATE"); }
        int maximum() { return (local()||workbook()?1024:5)*1048576; }
        boolean accepts(String mime,long bytes) {
            return settings.path("allowedTypes").isArray() && contains(settings.path("allowedTypes"),mime)
                    && bytes<=settings.path("maxBytes").asLong() && (!mime.startsWith("image/") || bytes<=5242880L);
        }
        Map<String,Object> limits() {
            var limits=new LinkedHashMap<String,Object>();
            if (local()) limits.put("maxMultipartTtlSeconds",86400);
            limits.putAll(Map.of("accessModes",modes(),"canShare",ATTACHMENT.equals(purpose),"maxBytes",maximum(),
                    "allowedTypes",types(),"maxUploadTtlSeconds",1800,"maxShareSeconds",604800,
                    "sizes",workbook()?List.of():SIZES,"maxRetentionDays",3650));
            return limits;
        }
        ObjectNode view(ManagementGate.Rights auth,boolean detail) {
            var v=settings.deepCopy().put("id",id).put("purpose",purpose).put("version",Long.toString(version));
            v.putArray("operations").add(code(POLICY,"read"));
            if (auth.permits("update",null)) v.withArray("operations").add(code(POLICY,"update"));
            if (detail) v.putPOJO("limits",limits());
            return v;
        }
    }
    static boolean contains(JsonNode choices,String value) {
        for (var node:choices) if (value.equals(node.textValue())) return true;
        return false;
    }
    static Template find(FileData data,String id,boolean lock) {
        var rows=data.db.query("SELECT * FROM file_policy WHERE policy_id=?"+(lock?" FOR UPDATE":""),
                (r,n)->new Template(id,r.getString("purpose"),r.getLong("revision"),
                        data.decode(r.getString("settings"),ObjectNode.class)),id);
        found(!rows.isEmpty());
        return rows.getFirst();
    }
    Object list(ManagementGate.Rights auth,Map<String,String> q) {
        auth.require("read",null);
        input(Set.of("keyword","purpose","page","pageSize").containsAll(q.keySet()));
        String purpose=q.get("purpose");
        input(purpose==null || PURPOSES.contains(purpose));
        var rows=data.db.query("SELECT * FROM file_policy ORDER BY policy_id",(r,n)->new Template(
                r.getString("policy_id"),r.getString("purpose"),r.getLong("revision"),data.decode(r.getString("settings"),ObjectNode.class)));
        access(auth.until().isAfter(data.fileClock.instant()));
        return new Page(q).slice(rows.stream().filter(p->purpose==null || purpose.equals(p.purpose))
                .filter(p->p.settings.path("name").asText().contains(q.getOrDefault("keyword","")))
                .map(p->p.view(auth,false)).toList());
    }

    private static int number(ObjectNode v,String k,int min,int max) {
        var n=v.path(k);
        input(n.isIntegralNumber() && n.canConvertToInt() && n.intValue()>=min && n.intValue()<=max);
        return n.intValue();
    }
    private static void choices(JsonNode list,Collection<String> options,boolean empty) {
        input(list.isArray() && (empty || !list.isEmpty()));
        Set<String> seen=new HashSet<>();
        for (var item:list) input(item.isTextual() && options.contains(item.textValue()) && seen.add(item.textValue()));
    }
    private static ObjectNode merge(Template policy,ObjectNode body) {
        var draft=policy.settings.deepCopy();
        revision(Long.toString(policy.version).equals(text(body,"expectedVersion")));
        var delta=body.deepCopy();
        delta.remove("expectedVersion");
        keys(delta,"name","access","allowShare","allowedTypes","maxBytes","sizes","uploadTtlSeconds",
                "multipartTtlSeconds","shareMaxSeconds","retentionDays","orphanDays","trashDays");
        input(!delta.isEmpty());
        draft.setAll(delta);
        if (draft.path("retentionDays").isNull()) draft.remove("retentionDays");
        if (draft.has("retentionDays")) number(draft,"retentionDays",1,3650);
        draft.put("name",text(draft,"name"));
        input(policy.modes().contains(text(draft,"access")) && draft.path("allowShare").isBoolean());
        boolean share=draft.get("allowShare").booleanValue();
        input(!share || ATTACHMENT.equals(policy.purpose) && "SHARED".equals(draft.path("access").textValue()));
        choices(draft.path("allowedTypes"),policy.types(),false);
        choices(draft.path("sizes"),policy.workbook()?List.of():SIZES,true);
        number(draft,"maxBytes",1,policy.maximum());
        number(draft,"uploadTtlSeconds",1,1800);
        if (draft.path("multipartTtlSeconds").isNull()) draft.remove("multipartTtlSeconds");
        if (draft.has("multipartTtlSeconds")) {
            input(policy.local());
            number(draft,"multipartTtlSeconds",1,86400);
        }
        number(draft,"shareMaxSeconds",share?1:0,share?604800:0);
        number(draft,"orphanDays",1,3650);
        number(draft,"trashDays",1,3650);
        return draft;
    }

    Object apply(ManagementGate.Rights auth,String id,ObjectNode body,String request) {
        auth.require("update",null);
        boolean save=request!=null;
        var delta=body.deepCopy();
        if (save) delta.remove(List.of("reason","previewId"));
        var old=find(data,id,save);
        var draft=merge(old,delta);
        var candidate=new Template(id,old.purpose,old.version+1,draft);
        var conflicts=new TreeSet<String>();
        java.security.MessageDigest digest;
        try { digest=java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
        long[] count={0};
        String scan="""
                SELECT c.file_id,c.revision,c.media,c.byte_count,c.tenant_id,o.state
                  FROM file_catalog c JOIN file_object o ON o.file_id=c.file_id
                 WHERE c.policy_id=? AND o.state<>'PURGED' ORDER BY c.file_id
                """;
        data.db.query(connection->{
            var statement=connection.prepareStatement(scan,java.sql.ResultSet.TYPE_FORWARD_ONLY,java.sql.ResultSet.CONCUR_READ_ONLY);
            statement.setString(1,id);
            // Connector/J 的普通 fetchSize 仍可能缓冲整个结果集。
            if ("MySQL".equals(connection.getMetaData().getDatabaseProductName())) statement.setFetchSize(Integer.MIN_VALUE);
            return statement;
        },(org.springframework.jdbc.core.RowCallbackHandler)r->{
            String tenant=r.getString(5);
            access(tenant==null || auth.cross().contains(tenant));
            count[0]++;
            digest.update((r.getString(1)+":"+r.getLong(2)+":"+r.getString(6)+";").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (!candidate.accepts(r.getString(3),r.getLong(4))) conflicts.add("SOURCE_LIMIT");
        });
        long now=data.fileClock.millis();
        long[] shares={0};
        data.db.query("SELECT share_id,revision FROM file_share WHERE policy_id=? AND revoked_at IS NULL AND expires_at>? ORDER BY share_id",
                (org.springframework.jdbc.core.RowCallbackHandler)r->{
                    shares[0]++;
                    digest.update((r.getString(1)+":"+r.getLong(2)+";").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                },id,now);
        String impact=HexFormat.of().formatHex(digest.digest()),hash=FileBindings.hash(canonical(data,delta));
        String owner=FileBindings.hash(auth.actor().key()+":"+new TreeSet<>(auth.cross()));
        access(auth.until().isAfter(data.fileClock.instant()));
        if (!save) {
            String preview=UUID.randomUUID().toString();
            data.db.update("DELETE FROM file_policy_preview WHERE expires_at<=?",now);
            data.db.update("INSERT INTO file_policy_preview VALUES(?,?,?,?,?,?)",preview,owner,id,hash,impact,now+300000);
            return Map.of("previewId",preview,"expiresAt",iso(now+300000),"affectedFiles",Long.toString(count[0]),
                    "affectedShares",Long.toString(shares[0]),"conflicts",conflicts);
        }
        revision(conflicts.isEmpty() && data.db.update("""
                DELETE FROM file_policy_preview WHERE preview_id=? AND actor_hash=? AND policy_id=?
                 AND draft_hash=? AND impact_hash=? AND expires_at>?
                """,text(body,"previewId"),owner,id,hash,impact,now)==1);
        String mode=draft.path("access").asText();
        if ("SHARED".equals(mode) && !draft.path("allowShare").asBoolean()) mode="PRIVATE";
        data.db.update("UPDATE file_policy SET revision=revision+1,settings=?,access_limit=?,orphan_days=? WHERE policy_id=?",
                data.encode(draft),mode,draft.path("orphanDays").asInt(),id);
        data.db.update("UPDATE file_share SET token_hash=NULL,revoked_at=?,revision=revision+1 WHERE policy_id=? AND revoked_at IS NULL",
                now,id);
        // 延长既有保留锁，已过清理提交点的对象不再回写。
        if (draft.path("retentionDays").asLong()>old.settings().path("retentionDays").asLong()) {
            long duration=draft.get("retentionDays").longValue()*DAY;
            data.db.update("""
                UPDATE file_catalog SET retain_until=(SELECT created_at+? FROM file_object o WHERE o.file_id=file_catalog.file_id)
                WHERE policy_id=? AND EXISTS (SELECT 1 FROM file_object o WHERE o.file_id=file_catalog.file_id
                  AND o.state NOT IN ('PURGING','PURGED') AND (retain_until IS NULL OR retain_until<o.created_at+?))
                """,duration,id,duration);
        }
        if (!"PUBLIC".equals(draft.path("access").textValue()))
            data.db.update("UPDATE file_catalog SET published=false,publication=publication+1,revision=revision+1,updated_at=? WHERE policy_id=? AND published=true",now,id);
        String auditId=audit(data,request,auth.actor().member(),null,"UPDATE_POLICY","COMMITTED",reason(body));
        // 只比较 merge 已校验的设置字段。保留显式清空，排除原因、预览凭据和请求元数据。
        var before=data.json.createObjectNode().put("version",old.version());
        var after=data.json.createObjectNode().put("version",candidate.version());
        delta.fieldNames().forEachRemaining(key->{
            if (!"expectedVersion".equals(key) && !Objects.equals(old.settings().get(key),draft.get(key))) {
                before.set(key,old.settings().get(key));
                after.set(key,draft.get(key));
            }
        });
        data.db.update("INSERT INTO file_policy_audit (audit_id,policy_id,changes_json) VALUES(?,?,?)",
                auditId,id,data.encode(Map.of("before",before,"after",after)));
        return candidate.view(auth,true);
    }
}
