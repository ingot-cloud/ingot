package com.ingot.release

import com.ingot.declarations.Workspace
import org.gradle.api.Project
import java.nio.file.*
import static com.ingot.release.ReleaseArchive.*

/**
 * 发布和交付的声明式输入。选项写在该环境 env.gradle 的 release 分组，
 * 同名 -P 参数只作单次覆盖。只在所选任务需要时解析。
 */
class ReleaseOptions {
    final Project root
    final String env
    final Map prefs
    final def session

    ReleaseOptions(Project root, String env) {
        this.root = root
        this.env = env
        session = root.ext.ingotImageSession
        prefs = session.release(env)
    }

    String getAuditMode() { prefs.getOrDefault('auditMode', Workspace.DEFAULT_AUDIT_MODE) }

    Object local(String field) { prefs[field] }

    Object option(String key, String field, Object fallback = null) {
        if (root.hasProperty(key)) return root.property(key)
        def value = local(field)
        return value == null ? fallback : value
    }

    /** 相对路径以项目根目录解析，与 -P 参数一致。 */
    Path path(Object text, String field) {
        check(text instanceof String && !text.isBlank(), "${field} 需要非空路径")
        return root.rootDir.canonicalFile.toPath().resolve(text).normalize()
    }

    private List<String> names(Object value, Collection allowed, String field) {
        if (value instanceof String) value = value.isBlank() ? [] : value.split(',', -1).collect { it.trim() }
        check(value instanceof List && value.every { it instanceof String && it in allowed } &&
                value.unique(false).size() == value.size(), "${field} 含未知或重复项。可选 ${allowed}")
        return (value as List<String>).sort(false)
    }

    /**
     * 本次的服务范围。-PingotServices 优先，其次是 release.delivery.services，
     * 都未指定时为全部服务。空列表表示不带服务。
     */
    List<String> scope(boolean reuse) {
        List explicit = null
        if (root.hasProperty('ingotServices')) explicit = session.selected(env)
        else if (local('delivery.services') != null) explicit = names(local('delivery.services'), session.enabled(env), 'delivery.services')
        check(!reuse || explicit == null || !explicit.empty, 'REUSE 不能指定空服务范围，请改用 OFFLINE 或 ONLINE')
        if (explicit != null) return explicit
        return reuse ? [] : session.enabled(env)
    }

    /** 本次选中的中间件。 */
    List<String> middleware() {
        names(option('ingotMiddleware','delivery.middleware',[]), ['mysql','redis','minio','nacos','xxl-job'], '中间件选择')
    }

    /** 需要由本仓库导出的中间件。指定 middlewareDir 时按已核验的外部输入处理，不导出。 */
    List<String> exported() {
        option('ingotMiddlewareDir','delivery.middlewareDir') != null ? [] : middleware()
    }

    Map delivery() {
        def mode = option('ingotDeliveryMode','delivery.mode','OFFLINE')
        check(mode in ['OFFLINE','ONLINE','REUSE'], 'delivery.mode 须为 OFFLINE、ONLINE 或 REUSE')
        boolean cliPath = root.hasProperty('ingotBasePackage'), cliDigest = root.hasProperty('ingotBasePackageSha256')
        check(cliPath == cliDigest, '单次已有包路径与可信摘要必须成对提供')
        def base = option('ingotBasePackage','basePackage'), digest = option('ingotBasePackageSha256','basePackageSha256')
        check(mode == 'REUSE' ? base && digest ==~ /[a-fA-F0-9]{64}/ : base == null && digest == null,
                '仅 REUSE 接受且需要已有标准包路径与独立的 SHA-256')
        return [mode:mode, base:base != null ? path(base, 'basePackage') : null, digest:digest?.toLowerCase(Locale.ROOT)]
    }

    Map customer() {
        def opts = delivery()
        opts.customer = segment(option('ingotCustomer','delivery.customer','generic') as String)
        opts.batch = segment(option('ingotDeliveryBatch','delivery.batch', UUID.randomUUID().toString()) as String)
        def envFlag = option('ingotIncludeEnvironment','delivery.includeEnvironment',false).toString()
        check(envFlag in ['true','false'], 'includeEnvironment 须为布尔值')
        opts.protect = envFlag == 'true'
        def cli = ['ingotEncryptionMode','ingotRecipientFile','ingotPassphraseFile']
        if (!opts.protect) check(!cli.any {root.hasProperty(it)}, '加密参数需要启用 includeEnvironment')
        else {
            def localMode = local('delivery.encryptionMode') ?: 'PUBLIC_KEY'
            opts.encryption = option(cli[0],'delivery.encryptionMode','PUBLIC_KEY')
            check(opts.encryption in ['PUBLIC_KEY','PASSPHRASE'], '未知的 encryptionMode')
            boolean pub = opts.encryption == 'PUBLIC_KEY'
            String field = pub ? 'recipientFile' : 'passphraseFile'
            String key = pub ? cli[1] : cli[2]
            check(!(local('delivery.recipientFile') != null && local('delivery.passphraseFile') != null) &&
                    !root.hasProperty(pub ? cli[2] : cli[1]), '凭据与加密方式冲突')
            check(localMode == opts.encryption || root.hasProperty(key), '切换加密方式须提供相应凭据')
            opts.credential = path(option(key, 'delivery.' + field), field)
            def output = session.outputPath()
            if (!pub) check(!opts.credential.startsWith(root.rootDir.canonicalFile.toPath()) && !opts.credential.startsWith(output),
                    '口令文件须在检出和输出根之外')
            opts.age = root.findProperty('ingotAgeTool') ?: 'ingot-age'
        }
        ['webBundle','platformDist','tenantDist','frontendTrust','proxyDir','middlewareDir'].each { field ->
            def value = option('ingot' + field.capitalize(),'delivery.' + field)
            if (value != null) opts[field] = path(value, field)
        }
        ['platformVersion','tenantVersion'].each { field ->
            def value = option('ingot' + field.capitalize(), 'delivery.' + field)
            if (value != null) opts[field] = segment(value.toString())
        }
        def digest = option('ingotWebSha256','delivery.webSha256')
        if (opts.webBundle) WebDelivery.select(opts, env, digest as String)
        else check(digest == null, 'webSha256 必须配套提供 webBundle')
        opts.middleware = middleware()
        check(!(opts.platformDist || opts.tenantDist) || opts.proxyDir, '前端需要配套的 proxyDir')
        check(!(opts.platformDist || opts.tenantDist) || opts.frontendTrust, '前端需要独立核验的 frontendTrust')
        return opts
    }
}
