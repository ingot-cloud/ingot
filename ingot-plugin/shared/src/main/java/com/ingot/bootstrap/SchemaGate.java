package com.ingot.bootstrap;

import java.util.Map;
import java.util.Set;

/**
 * <p>判断一个库该初装、跳过还是拒绝。不连接数据库，也不建议删除已有表。</p>
 *
 * @author jy
 * @since 1.0.0
 */
public final class SchemaGate {
    /** 库不存在或没有表。 */
    public static final String INITIALIZE = "initialize";
    /** 表集合和指纹与权威结构一致。 */
    public static final String SKIP = "skip";
    /** 存在无法自动接管的表或指纹。 */
    public static final String REJECT = "reject";
    /** 交付工具使用的历史表。它单独存在也不当作可重建的空库。 */
    public static final String HISTORY = "ingot_schema_history";

    private SchemaGate() {
    }

    /**
     * @param exists 目标库是否已经存在
     * @param shapes 现有业务表名到结构指纹。调用方不要把历史表放进来
     * @param expected 权威最终结构
     */
    public static String decide(boolean exists, Map<String, String> shapes, Map<String, String> expected) {
        if (!exists || shapes.isEmpty()) return INITIALIZE;
        if (shapes.keySet().equals(expected.keySet()) && shapes.entrySet().stream().allMatch(entry -> entry.getValue().equals(expected.get(entry.getKey()))))
            return SKIP;
        return REJECT;
    }

    /**
     * 去掉历史表后的结构。历史表不参与空库判断。
     */
    public static Map<String, String> withoutHistory(Map<String, String> shapes) {
        if (!shapes.containsKey(HISTORY)) return shapes;
        var copy = new java.util.LinkedHashMap<>(shapes);
        copy.remove(HISTORY);
        return Map.copyOf(copy);
    }

    /**
     * 只有历史表时仍拒绝自动初装，避免覆盖已有迁移记录。
     */
    public static boolean historyOnly(Set<String> tables) {
        return tables.equals(Set.of(HISTORY));
    }
}
