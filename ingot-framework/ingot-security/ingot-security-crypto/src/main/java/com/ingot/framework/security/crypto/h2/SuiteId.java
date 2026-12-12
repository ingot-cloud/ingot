package com.ingot.framework.security.crypto.h2;

/**
 * 绑定在 kid 上的套件。客户端不能在请求头里另选算法。
 */
public enum SuiteId {

    RSA_AES256GCM("RSA_AES256GCM", "SPKI_DER", 32, 256, HashKind.SHA256),
    SM2_SM4GCM("SM2_SM4GCM", "SM2_UNCOMPRESSED", 16, 113, HashKind.SM3);

    public enum HashKind {
        SHA256,
        SM3
    }

    private final String wireName;
    private final String keyFormat;
    private final int contentKeyLength;
    private final int wrappedKeyLength;
    private final HashKind hashKind;

    SuiteId(String wireName, String keyFormat, int contentKeyLength, int wrappedKeyLength, HashKind hashKind) {
        this.wireName = wireName;
        this.keyFormat = keyFormat;
        this.contentKeyLength = contentKeyLength;
        this.wrappedKeyLength = wrappedKeyLength;
        this.hashKind = hashKind;
    }

    public String wireName() {
        return wireName;
    }

    public String keyFormat() {
        return keyFormat;
    }

    public int contentKeyLength() {
        return contentKeyLength;
    }

    public int wrappedKeyLength() {
        return wrappedKeyLength;
    }

    public HashKind hashKind() {
        return hashKind;
    }

    public static SuiteId byName(String name) {
        for (SuiteId suite : values()) {
            if (suite.wireName.equals(name)) {
                return suite;
            }
        }
        throw new H2Exception(H2Exception.Kind.MALFORMED, "未知套件");
    }
}
