package com.ingot.framework.vc;

import com.ingot.framework.vc.common.VC;
import com.ingot.framework.vc.common.VCType;

/**
 * <p>Description  : VCRepository.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2023/4/27.</p>
 * <p>Time         : 9:37 AM.</p>
 */
public interface VCRepository {

    /**
     * 获取验证码
     *
     * @param key  验证码KEY
     * @param type 验证码类型 {@link VCType}
     * @return {@link VC}
     */
    VC get(String key, VCType type);

    /** 校验并消费同一份验证码。旧自定义实现须显式提供原子消费能力。 */
    default void consume(String key, VCType type, String presented) {
        throw new UnsupportedOperationException("Atomic verification is required");
    }

    /**
     * 保存验证码
     *
     * @param key  验证码KEY
     * @param code 验证码 {@link VC}
     */
    void save(String key, VC code);

    /**
     * 清空验证码
     *
     * @param key  验证码KEY
     * @param type 验证码类型 {@link VCType}
     */
    void clear(String key, VCType type);
}
