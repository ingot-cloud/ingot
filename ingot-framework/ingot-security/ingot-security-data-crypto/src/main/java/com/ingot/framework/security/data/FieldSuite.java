package com.ingot.framework.security.data;

import java.security.GeneralSecurityException;
import java.security.Provider;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.ingot.framework.commons.utils.EnumUtils;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.bouncycastle.jce.provider.BouncyCastleProvider;

/**
 * <p>注册 F1 可使用的认证加密套件，外部输入不能指定 JCA 算法或提供方。</p>
 * @author jy
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum FieldSuite {
    AES256GCM("AES256GCM", "AES", 32),
    SM4GCM("SM4GCM", "SM4", 16);

    /** 密文头及策略中的稳定标识。 */
    @EnumValue @JsonValue
    private final String value;
    /** 固定分组密码名称。 */
    private final String algorithm;
    /** 原始数据密钥字节数。 */
    private final int keyBytes;
    static final int IV_BYTES = 12;
    static final int TAG_BYTES = 16;
    private static final Provider BC = new BouncyCastleProvider();
    private static final Map<String, FieldSuite> BY_VALUE = EnumUtils.index(values(), FieldSuite::getValue);

    /** 精确解析套件名，未知标识拒绝。 */
    @JsonCreator
    public static FieldSuite getEnum(String value) {
        return EnumUtils.require(BY_VALUE, value);
    }

    byte[] apply(int mode, SecretKeySpec key, byte[] iv, byte[] aad, byte[] data) throws GeneralSecurityException {
        if (iv.length != IV_BYTES || !algorithm.equals(key.getAlgorithm()) || key.getEncoded().length != keyBytes) {
            throw new GeneralSecurityException();
        }
        String transformation = algorithm + "/GCM/NoPadding";
        Cipher cipher = this == SM4GCM ? Cipher.getInstance(transformation, BC)
                : Cipher.getInstance(transformation, "SunJCE");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BYTES * Byte.SIZE, iv));
        cipher.updateAAD(aad);
        return cipher.doFinal(data);
    }
}
