package com.ingot.framework.file;

import java.util.*;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.commons.model.iam.ImageUploadPurpose;

/**
 * <p>统一上传登记、业务事务与 File 收件校验的规范资源键。</p>
 * @author jy
 * @since 1.0.0
 */
public record ImageUse(ImageUploadPurpose purpose, String source, String domain, String resource,
                       String field, boolean targeted) {
    public static final String TENANT = "PLATFORM:iam-platform:tenant";
    public static final String APPLICATION = "PLATFORM:iam-platform:application";
    public static final String PLATFORM_MEMBER = "PLATFORM:iam-platform:member";
    public static final String TENANT_MEMBER = "TENANT:iam-tenant:member";
    public static final String USER = "PLATFORM:platform-member:user";

    /** 一种写入用途只登记一次。 */
    public static ImageUse of(ImageUploadPurpose p) {
        String resource = switch (p) {
            case PLATFORM_MEMBER_CREATE, PLATFORM_MEMBER_UPDATE -> PLATFORM_MEMBER;
            case TENANT_MEMBER_CREATE, TENANT_MEMBER_UPDATE, TENANT_MEMBER_REJOIN -> TENANT_MEMBER;
            case TENANT_SETTINGS_UPDATE, PLATFORM_TENANT_CREATE, PLATFORM_TENANT_UPDATE -> TENANT;
            case APPLICATION_CREATE, APPLICATION_UPDATE -> APPLICATION;
            case APP_USER_CREATE, APP_USER_UPDATE, APP_SELF_UPDATE -> USER;
        };
        String domain = switch (p) {
            case TENANT_MEMBER_CREATE, TENANT_MEMBER_UPDATE, TENANT_MEMBER_REJOIN, TENANT_SETTINGS_UPDATE -> "TENANT";
            case APP_SELF_UPDATE -> "APP";
            default -> "PLATFORM";
        };
        boolean targeted = switch (p) {
            case TENANT_MEMBER_REJOIN, PLATFORM_MEMBER_UPDATE, TENANT_MEMBER_UPDATE,
                 PLATFORM_TENANT_UPDATE, APPLICATION_UPDATE, APP_USER_UPDATE -> true;
            default -> false;
        };
        return new ImageUse(p, USER.equals(resource) ? "member" : "iam", domain, resource,
                APPLICATION.equals(resource) ? "icon" : "avatar", targeted);
    }

    public String code() { return purpose.getValue(); }

    /** 本人和当前组织只使用在线身份提供的目标。 */
    public String target(Actor actor, String id) {
        return switch (purpose) {
            case TENANT_SETTINGS_UPDATE -> actor.tenant();
            case APP_SELF_UPDATE -> actor.account();
            default -> id;
        };
    }

    public Key key(Actor actor, String id) {
        String tenant = switch (resource) {
            case TENANT -> id;
            case TENANT_MEMBER -> actor.tenant();
            default -> null;
        };
        return new Key(source,resource,tenant,id,field);
    }

    public static String owner(Key key) { return key.resource()+"/"+key.targetId(); }

    public Grant grant(Actor actor, String id) {
        Key key = key(actor,target(actor,id));
        return new Grant(key.targetId()==null ? "create/"+code() : owner(key),resource,field,
                key.resourceTenantId(),5242880,null);
    }

    public FileBindings.BindingRule rule() {
        return new FileBindings.BindingRule(source,resource,field,targeted,(initial,tenant,key,owner) ->
            key.targetId().matches("[1-9][0-9]{0,19}") && owner(key).equals(owner)
            && (TENANT.equals(resource) ? key.targetId().equals(key.resourceTenantId())
                    : Objects.equals(tenant,key.resourceTenantId()))
            && (code().endsWith("-create") ? ("create/"+code()).equals(initial) : owner.equals(initial)));
    }
}
