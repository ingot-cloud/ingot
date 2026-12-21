package com.ingot.framework.file;

import java.util.List;
import java.util.Set;
import com.ingot.cloud.file.api.FileProtocol.*;

/**
 * <p>实际来源必须同时提供写权限和批量业务投影。</p>
 * @author jy
 * @since 1.0.0
 */
public interface SourceImages {
    String source();

    enum AppStatus { ACTIVE, INVALID, LOCKED, CHANGE_PASSWORD, NO_TENANT }

    /** 仅由 Member 根据本次受签委托的在线身份判断。 */
    default AppStatus appStatus() { throw new SecurityException(); }

    /** 此次投影的所有允许项共用最早的授权边界。 */
    record Read(Set<String> refs, java.time.Instant until) {
        public Read {
            refs = Set.copyOf(refs);
            java.util.Objects.requireNonNull(until);
        }
    }

    default Read read(Actor actor, List<Item> items, boolean management, boolean download) {
        throw new SecurityException();
    }
    /** 仅持有任务的来源能证明导出已结束。 */
    default boolean artifactTerminal(String upload,com.fasterxml.jackson.databind.JsonNode probe) { return false; }
    /** 仅 IAM 平台授权权威实现。 */
    default java.util.List<com.ingot.cloud.file.api.FileManagement.Result> management(
            com.ingot.cloud.file.api.FileManagement.Check check) { throw new SecurityException(); }
    /** 来源明确声明可见的管理字段，默认无范围。 */
    default List<Scope> metadata(String resource, String action, Set<String> tenants) { return List.of(); }
    /** 管理读取不能借用普通业务缩略图资格。 */
    default Set<String> managed(Actor actor, List<Item> items) { return Set.of(); }

    /** 在同一次在线检查中返回上传授权截止。仅有本人资格的来源仍受实际 AT 约束。 */
    default java.time.Instant checkUpload(ImageUse use, String target) {
        requireWrite(use, target);
        return FileActor.until();
    }

    void requireWrite(ImageUse use, String target);

    default void requireOperation(ImageUse use,String target,FileBindings.Operation operation) {
        requireWrite(use,target);
    }
    default Set<String> downloads(Actor actor,List<Item> items) { return Set.of(); }
    Set<String> visible(Actor actor, List<Item> items);
}
