# ingot-audit 业务审计

在服务的 Gradle 依赖中加入 `implementation project(ingot.framework_audit)`。框架提供事件、字段保护、分页、归档流程及集中投递。IAM 和 File 使用 `AuditClient.create` 在启动时读取 [统一模式](../../nacos/README.md#平台操作审计与文件日志)。缺省 `LOCAL`，沿用业务库。

- `OFF` 在构造审计快照之前返回，授权来源、任务状态等业务事实照常维护。
- `LOCAL` 在原事务内写本地审计表，使用下文的查询和维护流程。
- `CENTRAL` 在同一事务内将安全快照交给 `AuditClient.enqueue`。由调度器投递到[审计服务](../../ingot-service/ingot-audit/README.md)，受权来源通过 `AuditClient.search` 获取候选并复核权限。只有该模式需要中心连接及发件箱。

## 写入一条审计

`@InAudit` 在类型上声明来源和允许采集的顶层字段。`AuditRecorder.forType` 一次读取声明，可跨线程复用。调用方在业务授权成功后提供可信身份、操作对象和已选取的字段摘要。每次操作单独创建事件构造器。

```java
import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.framework.audit.*;

@InAudit(source = "catalog", fields = {"name", "status"})
final class CatalogAudit {
    private static final AuditRecorder AUDIT = AuditRecorder.forType(CatalogAudit.class);

    static void updated(String actor, String tenant, String item, String trace,
                        ObjectNode before, ObjectNode after, AuditSink store) {
        var event = AuditEvent.builder().id(UUID.randomUUID().toString())
                .actorId(actor).tenantId(tenant).targetType("item").targetId(item)
                .action("UPDATE").result(AuditEvent.COMMITTED)
                .occurredAt(Instant.now()).traceId(trace);
        AUDIT.record(event, AUDIT.diff(before, after), store);
    }
}
```

- `AuditSink.append` 同步写入主记录及扩展行，返回写入的主记录数。主记录数必须等于 1，扩展行写入失败应抛异常。使用调用方的事务和连接，让异常向外传播，业务改动随之回滚。
- `diff` 只保留可见的实际差异。新增和清空的空侧记作 JSON `null`。已有业务摘要可传入 `new AuditChanges(before, after)` 保留原有快照语义。无差异的读取操作可用 `AuditChanges.EMPTY`。
- `fields` 使用精确字段名，`fieldEnums` 使用枚举常量名。写入时框架按声明裁剪顶层字段，递归移除结构中的密码、令牌、联系方式等敏感键。历史查询用 `project` 执行相同裁剪。
- 业务侧先解析存成文本的结构化数据，再交给记录器。自由文本、原因、标识符和嵌套业务内容由调用方审查。禁止把原始请求、凭证或未授权数据作为审计摘要。注解不会拦截方法或自动读取参数。

## 本地在线查询与归档

1. 校验访问权限及筛选条件，限定域、租户和对象范围。实现 `AuditQuery<T>.fetch`，按发生时间和唯一主键倒序查询，遵守传入的读取上限。`page` 默认使用调用方传入的页大小，允许 1 到 100，服务默认 20。探测行只用来判断下一页。按本页末行编码游标，仅对当前页做明细授权和名称补全。
2. 本地配置实现 `AuditRetention`，绑定时用 `validate` 拒绝负数。开关关闭时暂停归档与清理，0 表示对应阶段永久保留。在线期从操作发生时算，归档期从实际复制时算。
3. 继承 `AuditMaintenance<K>`，在各自的定时任务中调用 `runBatches`。任务入口保持在业务事务外，使用同一数据源的事务模板。锁定本批主键时用 `FOR UPDATE SKIP LOCKED`，所有复制和删除都限定在本批主键内。每轮先清理到期归档，再归档在线记录，每阶段最多 10 批，每批最多 200 条。行数不符或 SQL 异常时当前批回滚。

## 已接入服务的本地存储

| 服务 | 本地写入及查询 | Nacos 配置与调度 |
| --- | --- | --- |
| IAM | [授权审计](../../ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/application/audit/AuthorizationAuditWriter.java) 写入 `iam_authorization_audit`，保留平台和租户域、授权来源及版本关联 | `ingot.iam.audit-retention`，每小时第 25 分钟执行。仅处理平台域，默认在线永久保留 |
| File | [文件审计](../../ingot-service/ingot-file/ingot-file-provider/src/main/java/com/ingot/cloud/file/FileAuditWriter.java) 写入 `file_audit`，策略和存储明细关联原主键 | `ingot.file.audit-retention`，每小时第 15 分钟执行。读取、普通操作和关键操作默认分别在线保留 90、180 和 365 天 |

两个服务均使用 UTC，各自的 `archive-days` 默认 180 天。详见[配置和回滚](../../nacos/README.md#平台操作审计与文件日志)。安全事件继续使用原有记录链路。

运行框架和消费者回归测试可执行 `./gradlew :ingot-framework:ingot-audit:test :ingot-service:ingot-audit-service:test :ingot-service:ingot-bff:test :ingot-service:ingot-iam:ingot-iam-provider:test :ingot-service:ingot-file:ingot-file-provider:test`。
