package com.ingot.cloud.file.api;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * <p>FC1 来源服务协议。用户身份和业务键只由服务端还原。</p>
 * @author jy
 * @since 1.0.0
 */
public final class FileProtocol {
    private FileProtocol() {}

    /** 身份包含账号类型、应用和组织，禁止混用同号账号。 */
    public record Actor(String domain, String tenant, String account, String member, String type, String app) {
        /** 长度前缀避免身份片段拼接歧义。 */
        public String key() {
            return java.util.stream.Stream.of(domain, tenant, account, member, type, app)
                    .map(v -> v == null ? "-1:" : v.length() + ":" + v).collect(java.util.stream.Collectors.joining());
        }
    }

    /** 业务字段在来源库的唯一键，跨操作人共享。 */
    public record Key(String source, String resource, String resourceTenantId, String targetId, String field) {}

    /** 单次绑定的实际业务引用。 */
    public record Binding(String refId, String fileId, String uploadId) {}

    /** 事务提交后由来源重投，current 为空表示解绑。 */
    public record Event(String eventId, Key key, String actorKey, String ownerKey, long generation,
                        String previousRefId, Binding current, String operationId, Instant occurredAt) {}

    /** 缺序不能确认消费。 */
    public record Receipt(String eventId, String state, long appliedGeneration) {}

    /** 来源对单次上传的授权约束。 */
    public record Grant(String ownerKey, String resource, String field, String resourceTenantId,
                        long maxBytes, Instant expiresAt) {}

    /** 声明上传参数。 */
    public record UploadInput(String purpose, String targetId, String filename, String contentType,
                              long size, String sha256, String mode, String policyId) {
        /** 业务图片只能使用所属用途的默认模板。 */
        public UploadInput(String purpose,String targetId,String filename,String contentType,long size,String sha256,String mode) {
            this(purpose,targetId,filename,contentType,size,sha256,mode,null);
        }
        /** 禁止透传主体、组织、对象路径等非协议字段。 */
        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void unknown(String name, Object value) { throw new IllegalArgumentException("上传声明包含未登记字段"); }
    }

    /** 浏览器上传会话，绝不包含对象键。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Upload(String uploadId, String purpose, String mode, String state,
                         Instant expiresAt, long maxBytes, long receivedBytes, String fileId) {}

    /** 来源在本库锁定消费的凭证。 */
    public record Registration(String operationId, String uploadId, String fileId, String actorKey,
                               String ownerKey, String resourceTenantId, String purpose, String targetId,
                               Instant expiresAt, String digest) {}

    /** 在来源执行批量授权前逐项验证代次。 */
    public record Item(String refId, String fileId, String resource, String resourceTenantId,
                       String targetId, String field, long generation) {}

    /** 授权结论不可跨请求复用。 */
    public record Decision(String refId, String decision, Instant until) {}

    /** 目录投影的白名单。 */
    public record Scope(String resource, Set<String> tenantIds, Set<String> fields, Set<String> searchableFields,Instant until,boolean writable) {
        public Scope(String resource,Set<String> tenantIds,Set<String> fields,Set<String> searchableFields,Instant until) {
            this(resource,tenantIds,fields,searchableFields,until,false);
        }
        /** 业务对象治理均要求能更新对应字段，发布只适用于独立文件。 */
        public static boolean requiresWrite(String action) {
            return !Set.of("LIST","DETAIL","REFERENCES","AUDIT").contains(action);
        }
        /** 未另设业务截止时仍仅供当前请求使用。 */
        public Scope(String resource,Set<String> tenantIds,Set<String> fields,Set<String> searchableFields) {
            this(resource,tenantIds,fields,searchableFields,null);
        }
    }

    /** 派生图片规格及最长边。 */
    public enum Size {
        SMALL(64), MEDIUM(128), LARGE(256);
        private final int pixels;
        Size(int pixels) { this.pixels = pixels; }
        /** 图片最长边（像素）。 */
        public int pixels() { return pixels; }
    }

    /** 同一次请求只允许一种规格。 */
    public record Batch(List<String> refIds, Size size) {
        /** 批量查询仅接受标识与规格。 */
        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void unknown(String name, Object value) { throw new IllegalArgumentException("批量查询包含未登记字段"); }
    }
}
