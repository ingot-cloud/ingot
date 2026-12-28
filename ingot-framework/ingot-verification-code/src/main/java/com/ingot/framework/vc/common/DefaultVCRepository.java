package com.ingot.framework.vc.common;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import com.ingot.framework.vc.VCRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;

/**
 * <p>Description  : DefaultVCRepository.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2023/4/27.</p>
 * <p>Time         : 10:03 AM.</p>
 */
@RequiredArgsConstructor
public class DefaultVCRepository implements VCRepository {
    private static final byte[] COMPARE_DELETE = ("if redis.call('PTTL',KEYS[1]) > 0 and redis.call('GET',KEYS[1]) == ARGV[1] "
            + "then return redis.call('DEL',KEYS[1]) end return 0").getBytes(StandardCharsets.UTF_8);

    private final RedisTemplate<String, Object> redisTemplate;

    @Override
    public VC get(String key, VCType type) {
        String redisKey = VCConstants.getRepositoryKey(key, type);
        Object value = redisTemplate.opsForValue().get(redisKey);
        if (value == null) {
            return null;
        }
        return (VC) value;
    }

    @SuppressWarnings("unchecked")
    private byte[] serializeKey(String key) {
        return ((RedisSerializer<String>) redisTemplate.getKeySerializer()).serialize(key);
    }

    @Override
    public void consume(String key, VCType type, String presented) {
        byte[] rawKey = serializeKey(VCConstants.getRepositoryKey(key, type));
        Long consumed = redisTemplate.execute((RedisCallback<Long>) connection -> {
            byte[] raw = connection.stringCommands().get(rawKey);
            VC expected = raw == null ? null : (VC) redisTemplate.getValueSerializer().deserialize(raw);
            Utils.checkCode(presented, expected);
            // 比较原始字节，重发替换或其他请求已成功时不删除新码。
            return connection.scriptingCommands().eval(COMPARE_DELETE, ReturnType.INTEGER, 1, rawKey, raw);
        });
        if (!Long.valueOf(1).equals(consumed)) {
            Utils.throwCheckException("vc.check.expired");
        }
    }

    @Override
    public void save(String key, VC code) {
        if (code.getExpireIn() <= 0) {
            throw new IllegalArgumentException("Invalid code lifetime");
        }
        String redisKey = VCConstants.getRepositoryKey(key, code.getType());
        redisTemplate.opsForValue().set(redisKey, code, code.getExpireIn(), TimeUnit.SECONDS);
    }

    @Override
    public void clear(String key, VCType type) {
        String redisKey = VCConstants.getRepositoryKey(key, type);
        redisTemplate.delete(redisKey);
    }
}
