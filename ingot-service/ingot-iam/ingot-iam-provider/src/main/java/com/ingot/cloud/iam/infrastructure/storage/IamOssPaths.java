package com.ingot.cloud.iam.infrastructure.storage;

import com.ingot.framework.commons.model.common.FileRef;

/**
 * <p>只能持久化由本地绑定事务产生的引用标识。</p>
 * @author jy
 * @since 1.0.0
 */
public final class IamOssPaths {
    private IamOssPaths() {}

    public static String store(String avatar) {
        if (avatar!=null && FileRef.of(avatar)==null) throw new IllegalArgumentException("头像引用无效");
        return avatar;
    }
}
