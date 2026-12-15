package com.ingot.cloud.iam.infrastructure.persistence;

import java.util.Collection;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.ingot.framework.data.mybatis.crypto.FieldBindings;

/**
 * <p>仅供手写明文 H2 微型表的业务规则测试，密文集成测试单独装配生产插件。</p>
 * @author jy
 * @since 1.0.0
 */
public final class FixtureFields implements FieldBindings {
    @Override
    public <T> void eq(LambdaQueryWrapper<T> query, SFunction<T, String> getter, Number tenant, String value) {
        query.eq(getter, value);
    }

    @Override
    public <T> void in(LambdaQueryWrapper<T> query, SFunction<T, String> getter, Number tenant, Collection<String> values) {
        query.in(getter, values);
    }

    @Override
    public <T> void lastFour(LambdaQueryWrapper<T> query, SFunction<T, String> getter, String value) {
        throw new UnsupportedOperationException();
    }

    @Override
    public <T, V> void set(LambdaUpdateWrapper<T> update, SFunction<T, V> getter, Number tenant, Number id, V value) {
        update.set(getter, value);
    }

    @Override
    public <T> String index(SFunction<T, String> getter, Number tenant, String value) {
        return value;
    }

    @Override
    public <T> String read(SFunction<T, String> getter, Number tenant, Number id, String stored) {
        return stored;
    }
}
