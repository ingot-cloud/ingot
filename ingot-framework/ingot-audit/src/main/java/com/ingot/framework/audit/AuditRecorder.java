package com.ingot.framework.audit;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * <p>按来源声明构造业务审计，显式接收安全字段，在调用线程内同步写入。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class AuditRecorder {
    private final String source;
    private final Set<String> allowed;

    private AuditRecorder(InAudit declaration) {
        source = declaration.source();
        var names = new HashSet<>(Arrays.asList(declaration.fields()));
        for (var type : declaration.fieldEnums()) {
            for (var field : type.getEnumConstants()) names.add(field.name());
        }
        if (source.isBlank() || names.stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("审计来源和字段名称不能为空");
        }
        allowed = Set.copyOf(names);
    }

    /** 读取声明一次，结果可跨线程复用。未配置来源时拒绝初始化。 */
    public static AuditRecorder forType(Class<?> type) {
        var declaration = type.getDeclaredAnnotation(InAudit.class);
        if (declaration == null) throw new IllegalArgumentException("缺少 @InAudit 声明");
        return new AuditRecorder(declaration);
    }

    /** 从已经过业务权限校验的字段中提取白名单摘要，可用于历史数据读取。 */
    public ObjectNode project(ObjectNode fields) {
        return AuditChanges.project(allowed, fields);
    }

    /** 只保留实际发生变化的字段，缺失的一侧表示新增或清空。 */
    public AuditChanges diff(ObjectNode before, ObjectNode after) {
        return AuditChanges.diff(allowed, before, after);
    }

    /**
     * 在调用方事务中写入一条事件。存储层异常直接传播。
     *
     * @param builder 当前事件的一次性构造器，来源和变更由记录器填充
     * @param changes 业务提供的字段摘要，写入前强制应用声明的字段策略
     * @param sink 本地存储适配器
     * @throws IllegalStateException 主记录写入数量不等于一
     */
    public void record(AuditEvent.AuditEventBuilder builder, AuditChanges changes, AuditSink sink) {
        var safe = changes.filtered(allowed);
        if (sink.append(builder.source(source).changes(safe).build()) != 1) {
            throw new IllegalStateException("审计主记录写入数量异常");
        }
    }
}
