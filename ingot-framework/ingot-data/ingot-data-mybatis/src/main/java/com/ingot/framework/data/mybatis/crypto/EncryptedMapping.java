package com.ingot.framework.data.mybatis.crypto;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.core.toolkit.LambdaUtils;
import com.baomidou.mybatisplus.core.toolkit.StringUtils;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.ingot.framework.data.mybatis.common.crypto.EncryptedField;
import com.ingot.framework.security.data.FieldCrypto;
import com.ingot.framework.security.data.FieldCrypto.Column;
import org.apache.ibatis.reflection.property.PropertyNamer;

/**
 * <p>只从受信任的实体元数据构建列映射，SQL 标识不取自请求或密文。</p>
 * @author jy
 * @since 1.0.0
 */
final class EncryptedMapping {
    private static final ClassValue<Map<String, EncryptedMapping>> CACHE = new ClassValue<>() {
        @Override
        protected Map<String, EncryptedMapping> computeValue(Class<?> type) {
            Map<String, EncryptedMapping> fields = new LinkedHashMap<>();
            for (Field field : type.getDeclaredFields()) {
                if (field.isAnnotationPresent(EncryptedField.class)) {
                    fields.put(field.getName(), new EncryptedMapping(type, field));
                }
            }
            return Map.copyOf(fields);
        }
    };

    static Map<String, EncryptedMapping> fields(Object row) {
        return CACHE.get(row.getClass());
    }

    static EncryptedMapping of(SFunction<?, ?> getter) {
        var lambda = LambdaUtils.extract(getter);
        String name = PropertyNamer.methodToProperty(lambda.getImplMethodName());
        return Objects.requireNonNull(CACHE.get(lambda.getInstantiatedClass()).get(name), "未注册加密字段");
    }

    private final String table;
    final String column;
    final Field field;
    private final Field id;
    private final Field tenant;
    private final EncryptedField options;
    final Field index;
    final Field suffix;

    private EncryptedMapping(Class<?> type, Field field) {
        this.field = accessible(field);
        options = field.getAnnotation(EncryptedField.class);
        table = type.getAnnotation(TableName.class).value();
        TableField mapping = field.getAnnotation(TableField.class);
        column = mapping != null && !mapping.value().isEmpty()
                ? mapping.value() : StringUtils.camelToUnderline(field.getName());
        if (!column.matches("[a-zA-Z][a-zA-Z0-9_]*")
                || (field.getType() != String.class && field.getType() != byte[].class)
                || (options.searchable() && field.getType() != String.class)) throw invalid();
        id = property(type, "id");
        if (!id.isAnnotationPresent(TableId.class)) throw invalid();
        Field owner;
        try {
            owner = accessible(type.getDeclaredField("tenantId"));
        } catch (NoSuchFieldException ex) {
            if (options.tenantRequired()) throw invalid();
            owner = null;
        }
        tenant = owner;
        index = options.searchable() ? property(type, field.getName() + "Idx") : null;
        suffix = options.lastFour() ? property(type, field.getName() + "Last4Idx") : null;
        if (suffix != null && index == null) throw invalid();
    }

    private static Field accessible(Field field) {
        if (!field.trySetAccessible()) throw invalid();
        return field;
    }

    private static Field property(Class<?> type, String property) {
        try {
            return accessible(type.getDeclaredField(property));
        } catch (NoSuchFieldException failure) {
            throw invalid();
        }
    }

    Number rowId(Object row, boolean insert) throws IllegalAccessException {
        if (id.get(row) == null && insert && id.getType() == Long.class
                && id.getAnnotation(TableId.class).type() == IdType.ASSIGN_ID) {
            id.set(row, IdWorker.getId(row));
        }
        return (Number) Objects.requireNonNull(id.get(row), "加密字段缺少主键");
    }

    Number tenantId(Object row) throws IllegalAccessException {
        return tenant == null ? null : (Number) tenant.get(row);
    }

    private Column context(Number owner, String name) {
        if ((owner == null && options.tenantRequired()) || (tenant == null && owner != null)) throw invalid();
        return new Column(table, name, owner);
    }

    private String normalize(String value) {
        return options.ignoreCase() ? value.toLowerCase(Locale.ROOT) : value;
    }

    boolean matches(String actual, String expected) {
        return actual != null && expected != null && normalize(actual).equals(normalize(expected));
    }

    String digest(FieldCrypto crypto, Number owner, String value, boolean lastFour) {
        if (index == null || lastFour && suffix == null) throw invalid();
        if (value == null) return null;
        if (lastFour) {
            if (value.length() < 4) throw invalid();
            return crypto.index(context(owner, column + "_last4"), value.substring(value.length() - 4));
        }
        return crypto.index(context(owner, column), normalize(value));
    }

    Object encode(FieldCrypto crypto, Number owner, Number key, Object value) {
        if (value == null) return null;
        byte[] data = value instanceof byte[] bytes ? bytes : ((String) value).getBytes(StandardCharsets.UTF_8);
        String result = crypto.encrypt(context(owner, column), key, data);
        return field.getType() == byte[].class ? result.getBytes(StandardCharsets.US_ASCII) : result;
    }

    Object decode(FieldCrypto crypto, Number owner, Number key, Object value) {
        String text = value instanceof byte[] bytes ? new String(bytes, StandardCharsets.US_ASCII) : (String) value;
        byte[] result = crypto.decrypt(context(owner, column), key, text);
        return field.getType() == byte[].class ? result : new String(result, StandardCharsets.UTF_8);
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("无效的加密列映射或归属");
    }
}
