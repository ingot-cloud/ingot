package com.ingot.framework.file;

import java.io.IOException;
import java.util.*;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.ingot.framework.commons.model.iam.ImageUploadPurpose;
import static com.ingot.framework.commons.model.iam.ImageUploadPurpose.*;

/**
 * <p>在 DTO 别名合并和字段投影前解析 FC1 写入意图，保留原始键存在性。</p>
 * @author jy
 * @since 1.0.0
 */
public record ImageCommand(ImageUse use,String target,boolean supplied,String uploadId,String icon,byte[] canonical,byte[] dto) {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static final String MEMBER = "/v1/platform/member/user";
    private static final Map<String,ImageUploadPurpose> ROUTES=Map.ofEntries(
            Map.entry("POST /v1/platform/members",PLATFORM_MEMBER_CREATE),
            Map.entry("PATCH /v1/platform/members/#",PLATFORM_MEMBER_UPDATE),
            Map.entry("POST /v1/tenant/members",TENANT_MEMBER_CREATE),
            Map.entry("PATCH /v1/tenant/members/#",TENANT_MEMBER_UPDATE),
            Map.entry("POST /v1/tenant/members/#/rejoin",TENANT_MEMBER_REJOIN),
            Map.entry("POST /v1/platform/tenants",PLATFORM_TENANT_CREATE),
            Map.entry("PATCH /v1/platform/tenants/#",PLATFORM_TENANT_UPDATE),
            Map.entry("PUT /v1/tenant/settings",TENANT_SETTINGS_UPDATE),
            Map.entry("POST /v1/platform/applications",APPLICATION_CREATE),
            Map.entry("POST /v1/platform/applications/bundles",APPLICATION_CREATE),
            Map.entry("PUT /v1/platform/applications/#",APPLICATION_UPDATE),
            Map.entry("POST "+MEMBER,APP_USER_CREATE),
            Map.entry("PUT "+MEMBER,APP_USER_UPDATE),
            Map.entry("PUT "+MEMBER+"/#/base-info",APP_USER_UPDATE),
            Map.entry("PUT /v1/app/user",APP_SELF_UPDATE));

    public static ImageUse route(String method,String path) {
        var purpose=ROUTES.get(method+" "+path.replaceAll("/[1-9][0-9]*(?=/|$)","/#"));
        return purpose==null?null:ImageUse.of(purpose);
    }

    public static boolean validId(String id) {
        return id!=null && id.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    }

    public static ImageCommand parse(ImageUse use,String path,byte[] body) throws IOException {
        JsonNode root=JSON.readTree(body);
        boolean nested=path.endsWith("/bundles");
        JsonNode value=nested?root.path("application"):root;
        if (!value.isObject() || nested && (root.has("icon") || root.has("iconUploadId"))) throw new IllegalArgumentException();
        String name=use.field(), credential=name+"UploadId";
        if (value.has(name) && value.has(credential)) throw new IllegalArgumentException();
        String upload=value.path(credential).textValue();
        if (value.has(credential) && !validId(upload)) throw new IllegalArgumentException();
        String icon=null;
        if (value.has(name)) {
            if (value.get(name).isNull()) {
                if (use.code().endsWith("-create")) throw new IllegalArgumentException();
            } else {
                icon=value.get(name).textValue();
                if (!"icon".equals(name) || icon==null || !icon.matches("[a-z0-9][a-z0-9-]*:[a-z0-9][a-z0-9-]*"))
                    throw new IllegalArgumentException();
            }
        }
        String target=null;
        if (use.targeted()) {
            target=path.equals(MEMBER)?root.path("id").asText():Arrays.stream(path.split("/"))
                    .filter(v->v.matches("[1-9][0-9]*")).findFirst().orElseThrow();
            if (!target.matches("[1-9][0-9]{0,19}")) throw new IllegalArgumentException();
        }
        byte[] canonical=JSON.writeValueAsBytes(JSON.treeToValue(root,Map.class));
        // 原始键验证通过后才归一为已登记的逻辑字段，后续 FieldInputAdvice 不接受未知别名。
        if (upload!=null) {
            var fields=(com.fasterxml.jackson.databind.node.ObjectNode)value;
            fields.set(name,fields.remove(credential));
        }
        return new ImageCommand(use,target,value.has(name),upload,icon,canonical,
                upload==null?body:JSON.writeValueAsBytes(root));
    }
}
