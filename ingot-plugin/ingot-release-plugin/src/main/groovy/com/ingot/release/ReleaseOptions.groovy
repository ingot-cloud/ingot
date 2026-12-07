package com.ingot.release

import com.ingot.declarations.LiteralDeclarations
import org.gradle.api.Project
import java.nio.file.*
import static com.ingot.release.ReleaseArchive.*

/** 根和模块共用的声明式输入；只在所选任务需要时解析。 */
class ReleaseOptions {
    final Project root
    final String env, service
    final Map prefs
    final def session

    ReleaseOptions(Project root, String env, String service) {
        this.root = root
        this.env = env
        this.service = service
        session = root.ext.ingotImageSession
        def local = root.file('local.gradle')
        check(!Files.isSymbolicLink(local.toPath()), 'local.gradle 不能为链接')
        prefs = local.exists() ? LiteralDeclarations.release(local.getText('UTF-8')) : [:]
    }

    Object local(String field) { prefs["ingotRelease.environments.${env}.${field}"] }

    Object option(String key, String field, Object fallback = null) {
        if (root.hasProperty(key)) return root.property(key)
        def value = local(field)
        return value == null ? fallback : value
    }

    Path path(Object text, String field) {
        check(text instanceof String && !text.isBlank(), "${field} 需要非空路径")
        return root.rootDir.canonicalFile.toPath().resolve(text).normalize()
    }

    List<String> scope(boolean reuse) {
        List explicit = root.hasProperty('ingotServices') ? session.selected() : null
        if (service != null) {
            check(explicit == null || explicit == [service], '模块与显式服务范围冲突')
            return [service]
        }
        return explicit ?: (reuse ? [] : session.modules.keySet().toList().sort())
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
            def output = session.outputPath(prefs)
            if (!pub) check(!opts.credential.startsWith(root.rootDir.canonicalFile.toPath()) && !opts.credential.startsWith(output),
                    '口令文件须在检出和输出根之外')
            opts.age = root.findProperty('ingotAgeTool') ?: 'ingot-age'
        }
        ['platformDist','tenantDist','proxyDir','middlewareDir'].each { field ->
            def value = option('ingot' + field.capitalize(),'delivery.' + field)
            if (value != null) opts[field] = path(value, field)
        }
        ['platformVersion','tenantVersion'].each { field ->
            def value = option('ingot' + field.capitalize(), 'delivery.' + field)
            if (value != null) opts[field] = segment(value.toString())
        }
        def selected = option('ingotMiddleware','delivery.middleware',[])
        if (selected instanceof String) selected = selected.split(',', -1).collect { it.trim() }
        check(selected instanceof List && selected.unique(false).size() == selected.size() &&
                selected.every { it in ['mysql','redis','minio','nacos','xxl-job'] }, '中间件选择无效')
        opts.middleware = selected.sort(false)
        check(!(opts.platformDist || opts.tenantDist) || opts.proxyDir, '前端需要配套的 proxyDir')
        return opts
    }
}
