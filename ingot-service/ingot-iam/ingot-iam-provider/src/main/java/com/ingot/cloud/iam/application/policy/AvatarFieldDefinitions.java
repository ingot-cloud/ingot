package com.ingot.cloud.iam.application.policy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import com.ingot.framework.commons.model.iam.IamAction;
import com.ingot.framework.commons.model.iam.extension.ResourceKey;

/**
 * <p>只复用当前主库定义的不可变语法树。角色、成员范围、授权截止及字段求值不进入缓存。</p>
 * @author jy
 * @since 1.0.0
 */
final class AvatarFieldDefinitions {
    static final int MAX_ENTRIES = 128;
    static final int MAX_BYTES = 16 * 1024;
    private static final String VERSION = "field-json-v1/iam-v1";
    private final Map<Key, DefaultPolicyDefinitions.FieldBody> bodies = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Key, DefaultPolicyDefinitions.FieldBody> eldest) {
                    return size() > MAX_ENTRIES;
                }
            });

    private record Key(long tenantId, ResourceKey resource, IamAction action, String version, String digest) {
    }

    /** 从已读出的完整定义生成键。格式变化也重新解析，空值及超限定义均不驻留。 */
    DefaultPolicyDefinitions.FieldBody parse(long tenantId, ResourceKey resource, IamAction action, String definition) {
        if (definition == null || definition.length() > MAX_BYTES) {
            return DefaultPolicyDefinitions.parse(definition);
        }
        byte[] bytes = definition.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES || !definition.equals(new String(bytes, StandardCharsets.UTF_8))) {
            return DefaultPolicyDefinitions.parse(definition);
        }
        Key key;
        try {
            var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            key = new Key(tenantId, resource, action, VERSION, digest);
        } catch (NoSuchAlgorithmException unavailable) {
            return DefaultPolicyDefinitions.parse(definition);
        }
        var cached = bodies.get(key);
        if (cached != null) {
            return cached;
        }
        // JSON 解析不持有共享锁。解析失败按原语义抛出，不能回读历史定义。
        var parsed = DefaultPolicyDefinitions.parse(definition);
        if (parsed != null) {
            bodies.put(key, parsed);
        }
        return parsed;
    }
}
