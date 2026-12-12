package com.ingot.framework.security.crypto.utils;

import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.security.crypto.model.CryptoErrorCode;

/**
 * 传输加密的错误出口。固定密钥加解密已经删除。
 */
public final class CryptoUtils {

    private CryptoUtils() {
    }

    public static void throwError(CryptoErrorCode code) {
        throw new BizException(code);
    }

    public static void throwError(CryptoErrorCode code, String message) {
        throw new BizException(code.getCode(), message);
    }
}
