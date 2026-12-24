package com.ingot.cloud.file.api;

import java.time.Instant;
import java.util.*;

/**
 * <p>平台文件目录与在线授权 RPC 的共同白名单。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class FileManagement {
    private FileManagement() {}

    /** 供 BFF 在业务端口读取平台文件审计，不能用于浏览器控制入口。 */
    public static final String AUDIT_QUERY = "/inner/file/v1/platform/audits";
    /** 只核验当前平台会话的文件审计读取权限并返回审计模式。 */
    public static final String AUDIT_CAPABILITY = AUDIT_QUERY + "/capability";

    /** 内网复核只返回一项固定裁决及失效边界。 */
    public static final String SHARE_AUTHORITY="/inner/file/v1/shares/authority";
    /** 仅由 File 从已落库的分享记录还原。 */
    public record Creator(String accountId,String memberId) {}
    /** 实时资格的版本指纹和本次裁决截止。 */
    public record Authority(boolean allowed,String version,String until) {
        public static Authority denied() { return new Authority(false,null,null); }
    }
    /** 治理权限归属的平台应用。 */
    public static final String APPLICATION="iam-platform";
    /** 文件、策略、存储及审计的独立授权资源。 */
    public static final String OBJECT="file-object", POLICY="file-policy", STORAGE="file-storage", SHARE="file-share", AUDIT="file-audit";
    /** 仅用于独立资源的上传目的。 */
    public static final String UPLOAD="platform-file-upload";
    /** 平台自有引用的完整资源键。 */
    public static final String RESOURCE="PLATFORM:iam-platform:file-object";
    /** 向 IAM 精确询问的动作集合。 */
    public static final Map<String,List<String>> ACTIONS=Map.of(
            OBJECT,List.of("read","detail","references","upload","preview","download","configure","disable","enable",
                    "delete","trash","restore","purge","publish","unpublish","cross-tenant"),
            POLICY,List.of("read","update"), STORAGE,List.of("read","create","update","quota","migrate"),
            SHARE,List.of("read","create","revoke"), AUDIT,List.of("read"));
    /** 允许进入治理写路径的操作。 */
    public static final Set<String> MUTATIONS=Set.of("create","quota","migrate","revoke","update","upload","configure","disable","enable","delete",
            "restore","purge","publish","unpublish");
    /** 需 IAM 额外核验直接分配的操作。系统超级管理员资格仅适用于文件策略修改、空间新建、更新及配额。 */
    public static final Set<String> EXPLICIT=Set.of("preview","download","purge","publish","unpublish","cross-tenant","update",
            "create","quota","migrate");

    /** 拼接前校验完整资源与精确动作。 */
    public static String code(String resource,String action) {
        if (!ACTIONS.getOrDefault(resource,List.of()).contains(action)) throw new IllegalArgumentException();
        return APPLICATION+":"+resource+":"+action;
    }
    /** 请求不携带操作者身份。 */
    public record Check(String requestId,String resource,List<String> actions,String scopeKind,Set<String> tenantIds) {}
    /** 组织集合不使用通配符。 */
    public record Range(String kind,Set<String> tenantIds) {}
    /** 限本次请求的在线判定。explicit 表示该资源和操作要求的额外资格已通过 IAM 核验。 */
    public record Result(String action,boolean allowed,boolean explicit,Range scope,Instant until) {}
}
