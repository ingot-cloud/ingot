package com.ingot.framework.security.crypto;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * <p>Description  : 加密属性.</p>
 * <p>Author       : wangchao.</p>
 * <p>Date         : 2023/9/25.</p>
 * <p>Time         : 10:30 AM.</p>
 */
@Getter
@Setter
@ConfigurationProperties(prefix = InCryptoProperties.PREFIX)
public class InCryptoProperties {
    /** 加密协议配置唯一前缀，供属性绑定与条件装配共同使用。 */
    public static final String PREFIX = "ingot.security.crypto";
    /**
     * h2 传输加密配置。
     */
    private Hybrid hybrid = new Hybrid();

    /**
     * <p>信封加密（HYBRID）的配置项集合。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    @Getter
    @Setter
    public static class Hybrid {
        /** HYBRID 配置前缀；不得与旧 ingot.crypto 前缀混用。 */
        public static final String PREFIX = InCryptoProperties.PREFIX + ".hybrid";
        /**
         * 当前活跃密钥版本，必须等于清单里的 activeKid。
         */
        private String activeKid;
        /**
         * 多版本密钥对，key 为 kid
         */
        private Map<String, KeyPair> keyPairs = new LinkedHashMap<>();
        /**
         * 防重放命名空间
         */
        private String replayNamespace = "crypto";
        /**
         * 验清单用的根公钥，X.509 SPKI 的标准 Base64。重叠期可以同时放上一把。
         */
        private List<String> trustedRoots = new ArrayList<>();
        /**
         * 离线签好的紧凑 JWS。双签时两条 JWS 用一个换行连接。
         */
        private String keySet = "";
        /**
         * 服务看到的路径前面要拼上的网关入口前缀。BFF 为空，IAM 为 /iam，Member 为 /member。
         */
        private String gatewayPrefix = "";
        /**
         * 密文上限。实现内硬上限 1 MiB，配置只能调低。
         */
        private int maxBodyBytes = 1024 * 1024;
    }

    /**
     * <p>Base64 编码的非对称密钥对（X509 公钥 / PKCS8 私钥）。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    @Getter
    @Setter
    public static class KeyPair {
        /**
         * 公钥，X509 Base64
         */
        private String publicKey;
        /**
         * 私钥，PKCS8 Base64
         */
        private String privateKey;
        /**
         * 套件标识。缺省按 RSA_AES256GCM。
         */
        private String suite = "RSA_AES256GCM";
    }
}
