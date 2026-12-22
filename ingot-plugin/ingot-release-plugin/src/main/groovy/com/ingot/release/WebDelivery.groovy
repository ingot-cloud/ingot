package com.ingot.release

import java.nio.file.Files
import java.nio.file.Path
import static com.ingot.release.ReleaseArchive.*

/** 两仓共享 web.json。只复制明确选中的文件，保留原有 dist 和 h2 校验。 */
final class WebDelivery {
    private static final List ENDS = ['platform', 'tenant']
    private static final List TEMPLATES = ['Dockerfile', 'app.conf.template', 'api.conf.template', 'ingress.conf.template',
            'file.locations.conf', 'file.private.conf.template', 'edge.inc']
    private static final List FILE_ENTRY = ['file.h1.conf', 'file-entry.js']
    private static final List FILE_TOOLS = ['tools/render_file_pool.py', 'tools/site_profile.py']
    private static final List DELIVERY = ['deploy.sh', 'README.md', 'frontend.example.yaml', 'images.tsv']

    static void select(Map opts, String env, String expected) {
        check(!opts.platformDist && !opts.tenantDist && !opts.proxyDir && !opts.platformVersion && !opts.tenantVersion,
                'webBundle 与独立 dist、版本、proxyDir 互斥')
        Path source = opts.webBundle
        Path descriptor = source.resolve('web.json')
        check(expected ==~ /[a-f0-9]{64}/ && sha(descriptor) == expected, '请独立核对 webSha256')
        Map web = read(descriptor)
        check(web.schema == 3 && web.environment == env && web.arch in ['arm64','amd64'] &&
                web.mode in ['STANDALONE','EXTERNAL','NGINX_PROXY'] &&
                web.profile ==~ /[a-z0-9][a-z0-9_-]{0,48}/ && web.apps instanceof Map &&
                !web.apps.isEmpty() && ENDS.containsAll(web.apps.keySet()), '前端清单站点、环境或应用无效')
        check(web.deployment instanceof Map && web.deployment.keySet() == DELIVERY.toSet() &&
                web.deployment.values().every { it ==~ /[a-f0-9]{64}/ }, '前端部署文件清单无效')
        check(web.images.keySet() == web.apps.keySet() + ['tools'] + (web.mode == 'STANDALONE' ? ['ingress'] : []),
                '前端镜像与所选应用或工具不一致')
        check(web.images.tools.local ==~ /ingot-web-tools:[a-zA-Z0-9_.-]+/, '前端工具镜像无效')
        web.apps.keySet().each { end ->
            opts[end + 'Dist'] = source.resolve(end)
            opts[end + 'Version'] = segment(web.version)
        }
        opts.proxyDir = source.resolve('proxy')
        opts.web = web
        opts.webSha256 = expected
    }

    private static String tree(Path dir) {
        String text = files(dir).collect { String name -> name + '\u0000' + sha(dir.resolve(name)) + '\n' }.join('')
        return sha(text.getBytes('UTF-8'))
    }

    static void stage(ReleaseJob job, Path extras, Map choices, Map components, FrontendTrust trust) {
        Map web = choices.web
        Path source = choices.webBundle, dir = extras.resolve('frontend')
        String platform = 'linux/' + web.arch
        check(job.platforms.contains(platform) && web.action == (job.transport == 'offline' ? 'pack' : 'push'),
                '前端平台或在线/离线方式不匹配')
        check(web.trust == trust.markerDigest(), '前端镜像信任策略不符')
        web.apps.each { end, digest ->
            check(tree(dir.resolve(end)) == digest, '前端目录摘要不匹配')
        }
        check(tree(dir.resolve('proxy')) == web.proxy, '前端代理模板摘要不匹配')
        // schema 3 旧包无独立生成器。每组配套文件须成对交付，最终核对整个 nginx 目录摘要。
        def templates = TEMPLATES.toList()
        [FILE_ENTRY, FILE_TOOLS].each { group ->
            if (group.any { Files.exists(source.resolve('nginx/' + it)) }) templates.addAll(group)
        }
        check(!templates.containsAll(FILE_TOOLS) || templates.containsAll(FILE_ENTRY), '文件代理工具缺少配套入口')
        (['web.json'] + templates.collect { 'nginx/' + it }).each { name ->
            copy(source.resolve(name), dir.resolve(name))
            job.options.session.scanPublic(dir.resolve(name), name)
        }
        check(sha(dir.resolve('web.json')) == choices.webSha256 && tree(dir.resolve('nginx')) == web.nginx,
                '前端清单或入口模板已变化')
        // 只组装前端提供的受核准文件，不执行输入包中的脚本。
        web.deployment.each { name, digest ->
            Path file = dir.resolve(name)
            copy(source.resolve(name), file)
            check(sha(file) == digest, "前端部署文件摘要不符 ${name}")
            job.options.session.scanPublic(file, name)
        }
        def rows = web.images.collect { name, image ->
            [name, web.action, web.arch, image.digest ?: image.local, image.id, image.imageId, image.sha256].join('\t')
        }
        def index = Files.readAllLines(dir.resolve('images.tsv'))
        check(index.size() == rows.size() && index.toSet() == rows.toSet() && index[0].startsWith('tools\t'),
                '镜像索引与清单不符')
        put(dir, 'SHA256SUMS', choices.webSha256 + '  web.json\n')
        web.images.each { name, image ->
            check(image.local ==~ /ingot-(?:admin|admin-platform|ingress|web-tools):[a-zA-Z0-9_.-]+/ &&
                    image.imageId ==~ /sha256:[a-f0-9]{64}/ && image.file == "images/${name}.tar",
                    '前端镜像标识无效')
            Path tar = dir.resolve(image.file)
            copy(source.resolve(image.file), tar)
            check(sha(tar) == image.sha256, '前端镜像 TAR 摘要不符')
            job.options.session.verifyRecorded(tar, [reference:image.local, imageId:image.imageId, platform:platform])
            if (job.transport == 'online') {
                check(image.digest ==~ /[a-z0-9.\/:_-]+@sha256:[a-f0-9]{64}/, '前端仓库缺少固定摘要')
                Files.delete(tar)
            }
        }
        components.proxy.web = [profile:web.profile, mode:web.mode, sha256:choices.webSha256,
                                platform:platform, entry:'frontend/deploy.sh', manifest:'frontend/web.json',
                                launcherSha256:web.deployment['deploy.sh']]
    }
}
