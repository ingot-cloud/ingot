package com.ingot.framework.data.mybatis.crypto;

import java.lang.reflect.Field;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Constants;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.ingot.framework.security.data.FieldCrypto;
import lombok.RequiredArgsConstructor;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.executor.resultset.ResultSetHandler;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;

/**
 * <p>写 SQL 生成前加密实体，JDBC 参数绑定后恢复入参，查询在首次结果映射时解密，避免缓存命中重复处理。</p>
 * @author jy
 * @since 1.0.0
 */
@RequiredArgsConstructor
@Intercepts({
        @Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class}),
        @Signature(type = ResultSetHandler.class, method = "handleResultSets", args = Statement.class)
})
public final class FieldCryptoInterceptor implements Interceptor, FieldBindings {
    private final FieldCrypto crypto;

    /** <p>写入期间临时替换的属性，在任何退出路径按逆序还原。</p>
     * @author jy
     * @since 1.0.0
     */
    private record Original(Object row, Field field, Object value) {}

    /** 处理单条、MP 批执行与集合入参。 */
    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        if (invocation.getArgs()[0] instanceof MappedStatement statement) {
            var originals = new ArrayList<Original>();
            try {
                write(invocation.getArgs()[1], statement.getSqlCommandType() == SqlCommandType.INSERT, originals);
                return invocation.proceed();
            } finally {
                for (var old : originals.reversed()) old.field.set(old.row, old.value);
            }
        }
        Object result = invocation.proceed();
        if (result instanceof List<?> rows) {
            for (Object row : rows) {
                if (row == null) continue;
                for (var binding : EncryptedMapping.fields(row).values()) {
                    Object value = binding.field.get(row);
                    if (value != null) binding.field.set(row, binding.decode(crypto, binding.tenantId(row),
                            binding.rowId(row, false), value));
                    if (binding.index != null) binding.index.set(row, null);
                    if (binding.suffix != null) binding.suffix.set(row, null);
                }
            }
        }
        return result;
    }

    private void write(Object row, boolean insert, List<Original> originals) throws IllegalAccessException {
        if (row == null) return;
        if (row instanceof Map<?, ?> parameters) {
            for (String name : List.of(Constants.ENTITY, "list", "collection")) {
                if (parameters.containsKey(name)) {
                    write(parameters.get(name), insert, originals);
                    return;
                }
            }
            return;
        }
        if (row instanceof Iterable<?> batch) {
            for (var item : batch) write(item, insert, originals);
            return;
        }
        for (var binding : EncryptedMapping.fields(row).values()) {
            Object plain = binding.field.get(row);
            Number tenant = binding.tenantId(row);
            if (binding.index != null) replace(originals, row, binding.index, binding.digest(crypto, tenant, (String) plain, false));
            if (binding.suffix != null) replace(originals, row, binding.suffix, binding.digest(crypto, tenant, (String) plain, true));
            if (plain != null) replace(originals, row, binding.field,
                    binding.encode(crypto, tenant, binding.rowId(row, insert), plain));
        }
    }

    private void replace(List<Original> originals, Object row, Field field, Object value) throws IllegalAccessException {
        originals.add(new Original(row, field, field.get(row)));
        field.set(row, value);
    }

    @Override
    public <T> void eq(LambdaQueryWrapper<T> query, SFunction<T, String> getter, Number tenant, String value) {
        var binding = EncryptedMapping.of(getter);
        query.apply(binding.column + "_idx = {0}", binding.digest(crypto, tenant, value, false));
    }

    @Override
    public <T> void in(LambdaQueryWrapper<T> query, SFunction<T, String> getter, Number tenant, Collection<String> values) {
        if (values.isEmpty()) throw new IllegalArgumentException("索引匹配集合不能为空");
        var binding = EncryptedMapping.of(getter);
        var params = new ArrayList<String>();
        var placeholders = new StringJoiner(",", binding.column + "_idx IN (", ")");
        for (String value : values) {
            if (value == null) throw new IllegalArgumentException("索引匹配值不能为空");
            placeholders.add("{" + params.size() + "}");
            params.add(binding.digest(crypto, tenant, value, false));
        }
        query.apply(placeholders.toString(), params.toArray());
    }

    @Override
    public <T> void lastFour(LambdaQueryWrapper<T> query, SFunction<T, String> getter, String value) {
        if (!value.matches("[0-9]{4}")) throw new IllegalArgumentException("手机号尾号须为四位数字");
        var binding = EncryptedMapping.of(getter);
        query.apply(binding.column + "_last4_idx = {0}", binding.digest(crypto, null, value, true));
    }

    @Override
    public <T, V> void set(LambdaUpdateWrapper<T> update, SFunction<T, V> getter, Number tenant, Number id, V value) {
        var binding = EncryptedMapping.of(getter);
        update.set(getter, binding.encode(crypto, tenant, id, value));
        if (binding.index != null) update.setSql(binding.column + "_idx={0}", binding.digest(crypto, tenant, (String) value, false));
        if (binding.suffix != null) update.setSql(binding.column + "_last4_idx={0}", binding.digest(crypto, tenant, (String) value, true));
    }

    @Override
    public <T> String index(SFunction<T, String> getter, Number tenant, String value) {
        return EncryptedMapping.of(getter).digest(crypto, tenant, value, false);
    }

    @Override
    public <T> String read(SFunction<T, String> getter, Number tenant, Number id, String stored) {
        return (String) EncryptedMapping.of(getter).decode(crypto, tenant, id, stored);
    }
}
