package com.ingot.release

import groovy.json.JsonSlurper
import java.nio.file.*
import static com.ingot.release.ReleaseArchive.*

/** 每种业务架构单独准备部署工具；发布前扫描并探测实际工具能力。 */
class ToolImages {
    static final List SOURCES = ['Dockerfile','.dockerignore','age/main.go','age/go.mod','age/go.sum','verify.py','nacos_client.py','instance.py','materials.py','components.py','database.py','change_plan.py','maintenance.py','ledger.py']
    final ReleaseJob job
    final Map<String, Map> staged = new TreeMap<>()

    ToolImages(ReleaseJob job) { this.job = job }

    void prepare(List images, boolean online) {
        def session = job.options.session
        def context = Files.createDirectory(job.temp.resolve('tool-context'))
        SOURCES.each { n -> copy(job.repo.resolve('deploy/release/tool').resolve(n), context.resolve(n)) }
        String recipe = sha(json(inventory(context, SOURCES)).getBytes('UTF-8'))
        images.groupBy { it.plan.platform }.each { platform, services ->
            def backend = services.first()
            def plan = backend.plan
            String arch = platform.tokenize('/').last()
            def dir = job.output.resolve(".work/${job.env}/${plan.buildId}/tools/${arch}")
            check(dir.toFile().canonicalFile.toPath() == dir, '工具输出路径含链接')
            Files.createDirectories(dir)
            def record = dir.resolve('tool.json')
            String ref = "${plan.registry}/ingot/deploy-tools:${plan.rootVersion}-${job.env}-${arch}-${plan.buildId}"
            session.locks.get().lock(Path.of(System.getProperty('user.home'), '.gradle', 'ingot-image-locks', sha(ref.getBytes('UTF-8'))))
            String selected = job.root.findProperty("ingotToolImage.${arch}")
            check(selected == null || selected ==~ /(?:[a-z0-9.\/:_-]+@)?sha256:[0-9a-f]{64}/, '已有工具镜像必须按 ID 或仓库摘要指定')
            def command = { args -> session.commands.checked(job.root.rootDir, [backend.docker] + args, '准备部署工具 ' + args[0]) }
            def info = { target -> new JsonSlurper().parseText(command(['image','inspect',target])).first() }
            Map data
            if (Files.exists(record)) {
                data = read(record)
                check(data.recipe == recipe && data.selected == selected && data.reference == ref, '工具镜像构建编号冲突')
            } else {
                def exists = session.commands.run(job.root.rootDir, [backend.docker,'image','inspect',ref])
                check(exists.code != 0 && (exists.err =~ /(?i)no such (image|object)/).find(), '本地工具标签已存在或无法核实')
                String selectedId
                if (selected) {
                    if (selected.contains('@') && session.commands.run(job.root.rootDir, [backend.docker,'image','inspect',selected]).code != 0)
                        command(['pull','--platform',platform,selected])
                    def image = info(selected)
                    check("${image.Os}/${image.Architecture}".toString() == platform, '已有部署工具平台错误')
                    selectedId = image.Id
                    command(['image','tag',selectedId,ref])
                } else command(['buildx','build','--provenance=false','--platform',platform,'--load','--tag',ref,context])
                def built = info(ref)
                check(!selected || built.Id == selectedId, '工具标签与所选镜像不符')
                data = [recipe:recipe, selected:selected, reference:ref, platform:platform, localId:built.Id]
                session.commands.write(record, data)
            }
            def actual = info(ref)
            check(actual.Id == (data.localId ?: data.imageId) && "${actual.Os}/${actual.Architecture}".toString() == platform, '本地工具镜像与记录不符')
            Path tar = dir.resolve('ingot-deploy-tools.tar')
            if (data.tarSha256 || Files.exists(tar)) {
                check(data.tarSha256 && Files.isRegularFile(tar, LinkOption.NOFOLLOW_LINKS) && sha(tar) == data.tarSha256, '工具 TAR 冲突')
                backend.verifyLocalArchive(tar, data, actual, ref, null)
            } else {
                def pending = Files.createTempFile(dir, '.tool-', '.tmp')
                try {
                    command(['image','save','--output',pending,ref])
                    backend.verifyLocalArchive(pending, data, actual, ref, null)
                    data.tarSha256 = sha(pending)
                    Files.move(pending, tar, StandardCopyOption.ATOMIC_MOVE)
                    session.commands.write(record, data)
                } finally { Files.deleteIfExists(pending) }
            }
            def versions = new JsonSlurper().parseText(command(['run','--rm','--pull=never','--network','none','--read-only','--user','65532:65532',actual.Id,'versions']))
            check(versions.targetProtocol == 2 && versions.fieldKeys == 1 && ['python','yaml','openssl','mysql','age','nacos'].every { versions[it] instanceof String && versions[it] }, '工具能力不完整')
            if (online) {
                backend.login()
                backend.remoteDigest(data, ref)
            }
            staged[platform] = [backend:backend, data:data, state:record, tar:tar, versions:versions]
        }
    }

    List collectInto(Path folder, String transport) {
        staged.collect { platform, item ->
            def data = read(item.state)
            Map row = [platform:platform, imageId:data.imageId, reference:data.reference, versions:item.versions, recipeSha256:data.recipe]
            if (transport == 'online') {
                def raw = job.options.session.commands.checked(job.root.rootDir, [item.backend.docker,'image','inspect',data.reference], '推送前核对工具镜像')
                def local = new JsonSlurper().parseText(raw).first()
                check(local.Id == (data.localId ?: data.imageId) && "${local.Os}/${local.Architecture}".toString() == platform, '工具标签已变化')
                item.backend.pushRecord(item.state, data, data.reference)
                row.repoDigest = data.repoDigest
                job.captureReference(folder,row,"references/tools-${platform.tokenize('/').last()}.json",item.backend.docker)
            } else {
                row.file = staged.size() == 1 ? 'images/ingot-deploy-tools.tar' : "images/${platform.split('/')[1]}/ingot-deploy-tools.tar".toString()
                copy(item.tar, folder.resolve(row.file))
                check(sha(folder.resolve(row.file)) == data.tarSha256, '归集时工具 TAR 变化')
                row.sha256 = data.tarSha256
            }
            return row
        }
    }
}
