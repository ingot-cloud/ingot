package com.ingot.framework.vc.common;

import java.util.ArrayList;
import java.util.List;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * <p>先检查全部配额，再一次提交。日计数仅在整组获准时续期。</p>
 * @author jy
 * @since 1.0.0
 */
public final class VCQuota {
    private VCQuota() {}

    private static final RedisScript<Long> SEND = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 1 then return 1 end
            local counts = {}
            for i = 2, #KEYS do
                local count = tonumber(redis.call('GET', KEYS[i]) or '0')
                if not count or count < 0 or count >= tonumber(ARGV[i]) then return i end
                counts[i] = count + 1
            end
            redis.call('SET', KEYS[1], '1', 'EX', ARGV[1])
            for i = 2, #KEYS do
                redis.call('SET', KEYS[i], counts[i], 'EX', 86400)
            end
            return 0
            """, Long.class);

    private static final RedisScript<Long> CHECK = RedisScript.of("""
            local count = tonumber(redis.call('GET', KEYS[1]) or '0')
            if not count or count < 0 or count >= tonumber(ARGV[1]) then return 0 end
            if count == 0 then
                redis.call('SET', KEYS[1], '1', 'EX', 60)
            else
                if redis.call('PTTL', KEYS[1]) <= 0 then return 0 end
                redis.call('INCR', KEYS[1])
            end
            return 1
            """, Long.class);

    /** 各配额使用原错误码，未知结果拒绝发送。 */
    public static void send(RedisTemplate<String, Object> redis, List<String> keys, List<String> errors,
                            int interval, int... limits) {
        if (interval <= 0 || keys.size() != limits.length + 1 || errors.size() != keys.size()) {
            throw new IllegalArgumentException("Invalid verification quota");
        }
        // 仅把启用的维度交给脚本。只限发送间隔时不引入任何跨键依赖。
        List<String> active = new ArrayList<>(List.of(keys.getFirst()));
        List<String> reasons = new ArrayList<>(List.of(errors.getFirst()));
        List<Integer> args = new ArrayList<>(List.of(interval));
        for (int i = 0; i < limits.length; i++) {
            if (limits[i] > 0) {
                active.add(keys.get(i + 1));
                reasons.add(errors.get(i + 1));
                args.add(limits[i]);
            }
        }
        Long result = redis.execute(SEND, active, args.toArray());
        if (result == null) {
            Utils.throwCheckException(reasons.getFirst());
        } else if (result != 0) {
            Utils.throwCheckException(reasons.get(Math.toIntExact(result) - 1));
        }
    }

    /** 首次检查开启一分钟固定窗口。未配置正数上限时跳过该维度。 */
    public static void check(RedisTemplate<String, Object> redis, String key, int limit, String error) {
        if (limit > 0 && !Long.valueOf(1).equals(redis.execute(CHECK, List.of(key), limit))) {
            Utils.throwCheckException(error);
        }
    }
}
