package com.ingot.release

import groovy.json.JsonSlurper
import java.nio.file.*
import static com.ingot.release.ReleaseArchive.*

/**
 * 把仓库随附的中间件组件导出到发布输出的 components 目录，供交付任务归集。
 * 版本和镜像只在 deploy/middleware/components.json 维护。
 * 同一版本、同一平台已导出且摘要一致时跳过。
 */
class MiddlewareExport {
    final ReleaseJob job
    private final def session

    MiddlewareExport(ReleaseJob job) {
        this.job = job
        session = job.options.session
    }

    /** 独立调用导出任务时按本次选定服务的平台映射导出。 */
    List<String> platforms() {
        def fallback = job.root.findProperty('ingotPlatform') ?: job.options.local('platform') ?: 'linux/amd64'
        check(fallback in ['linux/amd64','linux/arm64'], '目标平台仅支持 linux/amd64 或 linux/arm64')
        def selected = job.options.scope(false)
        if (!selected) return [fallback]
        return selected.collect { name ->
            job.root.findProperty("ingotPlatform.${name}") ?: job.options.local('platforms.' + name) ?: fallback
        }.unique(false).sort(false)
    }

    void run(List<String> platforms = platforms()) {
        List<String> names = job.options.exported()
        if (!names) return
        check(platforms && platforms.every { it in ['linux/amd64','linux/arm64'] }, '目标平台仅支持 linux/amd64 或 linux/arm64')
        Map catalog = ReleaseMaterials.catalog(job.repo)
        def missing = names.findAll { !catalog.components.containsKey(it) }
        check(!missing, "${missing} 不随仓库提供，请用 middlewareDir 指定已准备好的组件目录")
        Path base = session.outputPath().resolve('components')
        check(base.toFile().canonicalFile.toPath() == base, '组件输出路径含链接')
        Files.createDirectories(base)
        session.locks.get().lock(base.resolve('.export.lock'))
        String docker = session.dockerCommand()
        names.each { name -> export(name, catalog.registry, catalog.components[name], platforms, base.resolve(name), docker) }
    }

    private void export(String name, String registry, Map item, List<String> platforms, Path dir, String docker) {
        check(item.version instanceof String && item.image ==~ /[a-z0-9._\/-]+:[A-Za-z0-9_.-]+/ && !item.image.endsWith(':latest') &&
                item.compose instanceof String && item.persistence instanceof String && item.dependencies instanceof List,
                "中间件组件清单的 ${name} 不完整")
        segment(item.version)
        String reference = "${registry}/${item.image}"
        Path source = job.repo.resolve('deploy/middleware').resolve(name)
        List<String> sources = files(source)
        check(item.compose in sources, "${name} 缺少编排文件 ${item.compose}")
        Map hashes = new TreeMap(sources.collectEntries { [(it): sha(source.resolve(it))] })
        Map identity = [name:name, version:item.version, source:reference, compose:item.compose,
                        persistence:item.persistence, dependencies:item.dependencies, files:hashes]
        Path record = dir.resolve('component.json')
        List rows = []
        if (Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS)) {
            Map previous = read(record)
            if (previous.subMap(['version','source']) == identity.subMap(['version','source'])) rows = (previous.images ?: []) as List
        }
        Files.createDirectories(dir)
        // 配置文件每次以仓库内容为准，镜像只在版本或平台变化时重新导出。
        files(dir).findAll { !(it.startsWith('images/') || it.startsWith('references/')) }.each { Files.delete(dir.resolve(it)) }
        sources.each { n -> copy(source.resolve(n), dir.resolve(n)) }
        if (!rows) ['images','references'].each { dir.resolve(it).toFile().deleteDir() }
        platforms.each { platform ->
            def kept = rows.find { it.platform == platform }
            if (kept && current(dir, kept, reference)) {
                job.root.logger.lifecycle("中间件 ${name} ${item.version} ${platform} 已导出，跳过")
                return
            }
            rows.removeAll { it.platform == platform }
            rows << pull(name, reference, platform, dir, docker)
            session.commands.write(record, identity + [images:rows])
        }
        session.commands.write(record, identity + [images:rows.sort(false) { it.platform }])
    }

    private static boolean current(Path dir, Map row, String reference) {
        if (row.reference != reference || !(row.tar instanceof String) || !(row.manifest instanceof String) ||
                !(row.repoDigest instanceof String)) return false
        Path tar = dir.resolve(row.tar), manifest = dir.resolve(row.manifest)
        return Files.isRegularFile(tar, LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS) &&
                sha(tar) == row.sha256 && sha(manifest) == row.repoDigest.tokenize(':').last()
    }

    /** 按目标平台的仓库摘要拉取，导出后恢复本机原有标签，避免影响本机正在使用的同名镜像。 */
    private Map pull(String name, String reference, String platform, Path dir, String docker) {
        String arch = platform.tokenize('/').last()
        File cwd = job.root.rootDir
        def command = { List args, String step -> session.commands.checked(cwd, [docker] + args, step) }
        def identify = { String target ->
            def result = session.commands.run(cwd, [docker,'image','inspect',target])
            result.code == 0 ? new JsonSlurper().parseText(result.out).first() : null
        }
        job.root.logger.lifecycle("中间件 ${name} 拉取 ${reference}（${platform}）")
        String digest
        Path probe = dir.resolve(".manifest-${arch}.tmp")
        Files.deleteIfExists(probe)
        try {
            try {
                session.commands.captureManifest(cwd, docker, reference, probe)
            } catch (org.gradle.api.GradleException ignored) {
                check(false, "无法读取 ${reference} 的仓库清单。请确认已 docker login 且镜像存在")
            }
            Map index = read(probe)
            if (index.manifests instanceof List) {
                def entry = index.manifests.find { "${it.platform?.os}/${it.platform?.architecture}".toString() == platform }
                check(entry?.digest ==~ /sha256:[0-9a-f]{64}/, "${reference} 没有 ${platform} 的镜像")
                digest = entry.digest
            } else {
                digest = 'sha256:' + sha(probe)
            }
        } finally { Files.deleteIfExists(probe) }
        String pinned = reference.substring(0, reference.lastIndexOf(':')) + '@' + digest
        command(['pull','--platform',platform,pinned], "拉取 ${reference}（${platform}）")
        def image = identify(pinned)
        check(image && "${image.Os}/${image.Architecture}".toString() == platform, "${reference} 的实际平台不是 ${platform}")
        Path manifest = dir.resolve("references/${arch}.json")
        Files.deleteIfExists(manifest)
        session.commands.captureManifest(cwd, docker, pinned, manifest)
        check(sha(manifest) == digest.tokenize(':').last(), '中间件仓库清单摘要不符')
        String config = read(manifest).config?.digest
        check(config ==~ /sha256:[0-9a-f]{64}/ && image.Id in [digest, config],
                "${reference} 的仓库清单与镜像 ID 不符")
        Map row = [platform:platform, reference:reference, imageId:config, repoDigest:pinned,
                   manifest:"references/${arch}.json".toString()]
        session.locks.get().lock(Path.of(System.getProperty('user.home'), '.gradle', 'ingot-image-locks', sha(reference.getBytes('UTF-8'))))
        Files.createDirectories(dir.resolve('images'))
        Path pending = Files.createTempFile(dir.resolve('images'), '.export-', '.tmp')
        try {
            String before = identify(reference)?.Id
            try {
                if (before != image.Id) command(['image','tag',image.Id,reference], '标记待导出的中间件镜像')
                command(['image','save','--output',pending,reference], "导出 ${reference}")
            } finally {
                if (before == null) session.commands.run(cwd, [docker,'image','rm',reference])
                else if (before != image.Id) session.commands.run(cwd, [docker,'image','tag',before,reference])
            }
            session.verifyUpstream(pending, row)
            row.tar = "images/${arch}.tar".toString()
            row.sha256 = sha(pending)
            Files.move(pending, dir.resolve(row.tar), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(pending) }
        return row
    }
}
