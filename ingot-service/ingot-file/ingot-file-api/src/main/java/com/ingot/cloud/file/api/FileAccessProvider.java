package com.ingot.cloud.file.api;

import java.util.List;

import com.ingot.cloud.file.api.FileProtocol.*;

/**
 * <p>由应用显式注册的授权来源，使用原业务权限和字段投影。</p>
 * @author jy
 * @since 1.0.0
 */
public interface FileAccessProvider {
    /** 受信服务名。 */
    String source();
    /** 重验上传资格和目标。拒绝时不返回授权。 */
    Grant check(Actor actor, UploadInput input);
    /** 在来源库登记凭证，同号不同参数拒绝。 */
    String register(Actor actor, Registration upload);
    /** QUERY、CANCEL 或 EXPIRE 与业务绑定互斥。 */
    String resolve(String operationId, String uploadId, String intent);
    /** 以同一实时授权快照逐项判断，失败不能使用旧结果。 */
    List<Decision> access(Actor actor, String action, String variant, List<Item> items, long remainingMillis);
    /** 未声明目录能力时不返回任何授权。 */
    default List<Scope> metadata(Actor actor, String resource, String action, java.util.Set<String> tenants) { return List.of(); }
}
