package com.ingot.release

import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import java.util.regex.Pattern
import static com.ingot.release.ReleaseArchive.*

/**
 * <p>用独立交接的公开策略校验已经复制到交付暂存区的 h2 前端，拒绝混入其他根或世代的构建。</p>
 * @author jy
 * @since 1.0.0
 */
final class FrontendTrust {
    private static final String SPKI = 'MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE'
    private static final String PREFIX = 'ingot-h2-v1:'
    private static final Pattern ROOT = Pattern.compile(SPKI + '[A-Za-z0-9_+/=-]{86,88}')
    private static final Pattern PRIVATE = Pattern.compile(
            'MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEH|MEECAQAwEwYHKoZIzj0CAQYIKoZIzj0DAQcE|' +
            'MHcCAQEE|MII[A-Za-z0-9_+/-]{2,4}IBADANBgkqhkiG9w0BAQE|CRYPTO_HYBRID_PRIVATE_KEY_')
    private final String marker
    private final List<String> encoded
    private final Map evidence

    /** 只接受指定环境的一至两把不同的标准 Base64 P-256 SPKI。 */
    FrontendTrust(Path path, String env) {
        Map policy = read(path)
        def minimum = policy.minimumGeneration
        check(policy.keySet() == ['environment','minimumGeneration','roots'].toSet() && policy.environment == env &&
                (minimum instanceof Integer || minimum instanceof Long) && minimum >= 1 && minimum <= 9007199254740991L &&
                policy.roots instanceof List && policy.roots.size() in 1..2 && policy.roots.toSet().size() == policy.roots.size(),
                'frontendTrust 的环境、最低世代或根集合无效')
        def roots = policy.roots.collect { value ->
            check(value instanceof String && value.startsWith(SPKI) && value ==~ /[A-Za-z0-9+\/]{122}==/,
                    'frontendTrust 需要 P-256 SPKI 公钥')
            byte[] der = Base64.decoder.decode(value)
            check(Base64.encoder.encodeToString(der) == value, 'frontendTrust 根公钥编码不规范')
            KeyFactory.getInstance('EC').generatePublic(new X509EncodedKeySpec(der))
            return der
        }
        encoded = roots.collect { Base64.urlEncoder.withoutPadding().encodeToString(it) }
        marker = [PREFIX + env, minimum, *encoded].join(':')
        evidence = [environment:env, minimumGeneration:minimum, rootSpkiSha256:roots.collect { sha(it) }.sort()]
    }

    String markerDigest() { sha(marker.getBytes('UTF-8')) }

    /** 环境、最低世代和根在同一运行时常量中，逐端检查所有 JS、内联脚本和源映射。 */
    Map verify(Path dist, String end) {
        int matches = 0
        files(dist).findAll { it.toLowerCase(Locale.ROOT) ==~ /.*\.(?:[cm]?js|html|json|map|txt|css|svg|pem|key)/ }.each { name ->
            String text = Files.readString(dist.resolve(name))
            check(!PRIVATE.matcher(text).find(), "${end} 含私钥材料")
            def roots = ROOT.matcher(text)
            while (roots.find()) check(roots.group() in encoded, "${end} 含未授权的 h2 根")
            if (name.endsWith('.map')) return
            if (!text.contains(PREFIX)) return
            check(name ==~ /.*\.[cm]?js/ && text.count(PREFIX) == 1 &&
                    (text =~ /(["'`])${Pattern.quote(marker)}\1\.split\((["'`]):\2\)/).find(),
                    "${end} h2 环境、最低世代或根不匹配")
            matches++
        }
        check(matches == 1, "${end} 缺少唯一的 h2 构建输入，请按发布手册生成 trust.ts 后重建")
        return evidence
    }
}
