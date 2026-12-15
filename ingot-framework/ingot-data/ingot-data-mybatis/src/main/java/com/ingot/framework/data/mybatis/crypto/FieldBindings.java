package com.ingot.framework.data.mybatis.crypto;

import java.util.Collection;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;

/**
 * <p>显式绑定 Wrapper 中没有完整实体上下文的谓词、局部写入与别名投影。</p>
 * @author jy
 * @since 1.0.0
 */
public interface FieldBindings {
    /** 用认证后解出的实际字段复核身份匹配，索引被替换时禁止返回其他记录。 */
    static <T> T checked(T row, SFunction<T, String> getter, String expected) {
        if (row != null && !EncryptedMapping.of(getter).matches(getter.apply(row), expected)) {
            throw new IllegalStateException("字段索引与认证结果不符");
        }
        return row;
    }

    /** 用独立索引执行等值匹配，租户约束仍由仓储同时施加。 */
    <T> void eq(LambdaQueryWrapper<T> query, SFunction<T, String> getter, Number tenant, String value);

    /** 将完整值集合绑定到索引列，空集合拒绝执行，防止意外取消筛选。 */
    <T> void in(LambdaQueryWrapper<T> query, SFunction<T, String> getter, Number tenant, Collection<String> values);

    /** 仅对显式开启尾号查询的字段允许四位数字查询。 */
    <T> void lastFour(LambdaQueryWrapper<T> query, SFunction<T, String> getter, String value);

    /** 更新密文及关联索引，传入 null 同时清空。 */
    <T, V> void set(LambdaUpdateWrapper<T> update, SFunction<T, V> getter, Number tenant, Number id, V value);

    /** 为具名 SQL 返回索引值。 */
    <T> String index(SFunction<T, String> getter, Number tenant, String value);

    /** 还原具名查询的单列投影。 */
    <T> String read(SFunction<T, String> getter, Number tenant, Number id, String stored);
}
