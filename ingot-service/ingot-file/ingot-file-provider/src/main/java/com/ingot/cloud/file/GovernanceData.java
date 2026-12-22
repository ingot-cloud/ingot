package com.ingot.cloud.file;

import java.time.*;
import java.util.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.ImageUse;

import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.api.FileManagement.*;

/**
 * <p>治理写入的公共约束与同库审计。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class GovernanceData {
    private GovernanceData() {}
    static final long DAY=86_400_000L;
    static final String LOCAL="file";
    static final String MULTIPART_ENABLED="multipartEnabled";
    static final String ATTACHMENT="BUSINESS_ATTACHMENT", PUBLIC="PUBLIC_RESOURCE";
    static final String PDF="application/pdf", XLSX="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    static final Set<String> MEDIA=Set.of("image/png","image/webp","image/jpeg",PDF,XLSX);
    static String policy(UploadInput input,Grant grant) {
        if (UPLOAD.equals(input.purpose())) return Objects.requireNonNullElse(input.policyId(),ATTACHMENT);
        return switch (grant.resource()) {
            case ImageUse.APPLICATION -> "APPLICATION_ICON";
            case ImageUse.TENANT -> "TENANT_LOGO";
            case com.ingot.framework.file.Artifact.RESOURCE -> "EXPORT_FILE";
            default -> "MEMBER_AVATAR";
        };
    }
    static void index(FileData data,String file,UploadInput input,Grant grant,long now) {
        var policy=FilePolicies.find(data,policy(input,grant),true);
        var settings=policy.settings();
        if (!FilePolicies.contains(settings.path("allowedTypes"),input.contentType())) throw new FileFailure(415,"FileTypeRejected");
        if (input.size()>settings.path("maxBytes").asLong()) throw new FileFailure(413,"FileLimitExceeded");
        Long retain=settings.has("retentionDays")?now+settings.get("retentionDays").asLong()*DAY:null;
        data.db.update("""
            INSERT INTO file_catalog(file_id,revision,resource_code,tenant_id,filename,media,byte_count,policy_id,updated_at,retain_until)
            VALUES (?,1,?,?,?,?,?,?,?,?)
            """,file,grant.resource(),grant.resourceTenantId(),input.filename(),input.contentType(),input.size(),policy.id(),now,retain);
        FileCapacity.reserve(data,file,input.size());
    }
    static String audit(FileData data,String request,String actor,String file,String action,String result,String reason) {
        String id=UUID.randomUUID().toString();
        data.db.update("INSERT INTO file_audit VALUES(?,?,?,?,?,?,?,?)",id,
                data.fileClock.millis(),request,actor,file,action,result,reason);
        return id;
    }
    static void keys(JsonNode body,String... allowed) {
        input(body!=null && body.isObject());
        Set<String> names=Set.of(allowed);
        body.fieldNames().forEachRemaining(k->input(names.contains(k)));
    }
    static String text(JsonNode body,String key) {
        String value=body.path(key).textValue();
        input(value!=null && !value.isBlank() && value.length()<=200 && value.chars().noneMatch(Character::isISOControl));
        return value.strip();
    }
    static String reason(JsonNode body) {
        var value=text(body,"reason");
        input(!value.contains("/files/v1/shared/"));
        input(!value.matches("(?i).*(bearer\\s+|(?:token|password|secret|credential|密码|密钥)\\s*[:=]).*"));
        return value;
    }
    static void revision(boolean ok) { if (!ok) throw new FileFailure(409,"RevisionConflict"); }
    static String iso(long time) { return Instant.ofEpochMilli(time).toString(); }
    static Long time(String value) {
        try { return value==null?null:OffsetDateTime.parse(value).toInstant().toEpochMilli(); }
        catch (DateTimeException|ArithmeticException invalid) { throw new FileFailure(400,"InvalidArgument"); }
    }
    static void date(Map<String,Object> out,String name,Long millis) {
        if (millis!=null) out.put(name,iso(millis));
    }
    static int positive(String value,int limit) {
        input(value!=null && value.matches("[1-9][0-9]{0,8}"));
        int n=Integer.parseInt(value);
        input(n<=limit);
        return n;
    }
    /** 统一校验管理读请求的页码和每页上限。 */
    record Page(int page,int size) {
        Page(Map<String,String> q) {
            this(positive(q.getOrDefault("page","1"),10_000_000),positive(q.getOrDefault("pageSize","20"),100));
        }
        int start() { return (page-1)*size; }
        Map<String,Object> result(List<?> items,long total) {
            return Map.of("page",page,"pageSize",size,"items",items,"total",String.valueOf(total));
        }
        Map<String,Object> slice(List<?> rows) {
            return result(rows.stream().skip(start()).limit(size).toList(),rows.size());
        }
    }

    /** 操作号以规范化 JSON、路径及身份绑定，不存储敏感草稿。 */
    static String canonical(FileData data,JsonNode body) {
        if (body.isObject()) {
            var result=new TreeMap<String,String>();
            body.fields().forEachRemaining(e->result.put(e.getKey(),canonical(data,e.getValue())));
            return data.encode(result);
        }
        if (body.isArray()) {
            var values=new ArrayList<String>();
            body.forEach(v->values.add(canonical(data,v)));
            return data.encode(values);
        }
        return body.toString();
    }
}
