package com.ingot.plugin.assemble

import groovy.json.JsonSlurper
import org.gradle.api.Project
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import static com.ingot.plugin.assemble.ImageFiles.*

/** 在一个服务、环境、架构及批次内装配和核验不可变镜像。 */
class ServiceImage {
    final ImageFiles commands
    final Project module
    final Map plan
    final Path directory
    final String docker
    final Path context
    final Path record
    Path dockerfile

    ServiceImage(Project module, Map plan, Path directory, ImageFiles commands, String docker) {
        this.module = module
        this.commands = commands
        this.plan = plan
        this.directory = directory
        this.docker = docker
        context = directory.resolve('context')
        record = directory.resolve('image.json')
    }

    private String command(String step, List args) {
        return commands.checked(module.rootDir, [docker] + args, step)
    }

    private Map inspect(String ref, boolean allowMissing = false) {
        def result = commands.run(module.rootDir, [docker, 'image', 'inspect', ref])
        if (allowMissing && result.code != 0 && result.err =~ /(?i)no such (image|object)/) return null
        require(result.code == 0, "无法核对本地镜像 ${ref}")
        return new JsonSlurper().parseText(result.out).first() as Map
    }

    void stage() {
        def jar = module.tasks.named('ingotAssemble').get().stagedJar.toPath()
        require(Files.isRegularFile(jar) && Files.size(jar) > 0, '本次装配缺少服务 JAR')
        require(Files.isRegularFile(dockerfile) && !Files.isSymbolicLink(dockerfile), '缺少服务环境 Dockerfile')
        Map inputs = [jarSha256:sha(jar), dockerfileSha256:sha(dockerfile)]
        if (Files.exists(record)) {
            def previous = read(record)
            require(previous.plan == plan && previous.inputs == inputs, '相同构建编号的装配输入不同')
            checkContext(inputs)
            return
        }
        require(!Files.exists(context), '存在未核实的装配目录，请使用新编号')
        def temp = Files.createTempDirectory(directory, '.context-')
        try {
            Files.copy(jar, temp.resolve('app.jar'))
            Files.copy(dockerfile, temp.resolve('Dockerfile'))
            require(sha(temp.resolve('app.jar')) == inputs.jarSha256 && sha(temp.resolve('Dockerfile')) == inputs.dockerfileSha256,
                    '装配期间输入发生变化')
            Files.move(temp, context, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            if (Files.exists(temp)) temp.toFile().deleteDir()
        }
        write(record, [plan:plan, inputs:inputs])
    }

    private void checkContext(Map inputs) {
        require(context.toFile().list()?.sort() == ['Dockerfile','app.jar'] &&
                !Files.isSymbolicLink(context) && !Files.isSymbolicLink(context.resolve('app.jar')) &&
                !Files.isSymbolicLink(context.resolve('Dockerfile')) &&
                sha(context.resolve('app.jar')) == inputs.jarSha256 &&
                sha(context.resolve('Dockerfile')) == inputs.dockerfileSha256, '构建上下文与本批次输入不一致')
    }

    private boolean requiresBasePull() {
        def builder = command('检查 buildx 构建器', ['buildx','inspect','--bootstrap'])
        def supported = builder.readLines().findAll { it.trim().startsWith('Platforms:') }
                .collectMany { it.split(':', 2)[1].split(',').collect { it.trim().replace('*','') } }
        require(plan.platform in supported, "构建器未报告支持 ${plan.platform}")
        String recipe = Files.readString(context.resolve('Dockerfile'))
        def bases = (recipe =~ /(?im)^FROM\s+([^\s]+)\s*$/).collect { it[1] }
        require(bases.size() == 1, '服务 Dockerfile 需要可核验的基础镜像')
        if (bases.first() == 'scratch') return false  // Docker 内置的空根文件系统适用于两种目标平台。
        def base = inspect(bases.first(), true)
        if (base && "${base.Os}/${base.Architecture}".toString() == plan.platform) return false
        def manifest = remoteManifest(bases.first())
        if (manifest.manifests instanceof List) {
            require(manifest.manifests.any { "${it.platform?.os}/${it.platform?.architecture}".toString() == plan.platform },
                    "基础镜像不支持 ${plan.platform}")
        } else {
            def config = new JsonSlurper().parseText(command('读取远端基础镜像平台',
                    ['buildx','imagetools','inspect','--format','{{json .Image}}', bases.first()]))
            require("${config.os}/${config.architecture}".toString() == plan.platform, '基础镜像平台不匹配')
        }
        return true
    }

    private Map local(Map data) {
        def image = inspect(plan.reference)
        require(image.Id == (data.localId ?: data.imageId) && image.Id ==~ /sha256:[0-9a-f]{64}/, '本地镜像 ID 与批次记录不符')
        String actual = "${image.Os}/${image.Architecture}"
        require(actual == plan.platform, "实际镜像平台 ${actual} 与 ${plan.platform} 不符")
        String options = image.Config.Env.findAll { it.startsWith('JAVA_OPTS=') || it.startsWith('JAVA_TOOL_OPTIONS=') ||
                it.startsWith('JDK_JAVA_OPTIONS=') }.collect { it.substring(it.indexOf('=') + 1) }.join(' ')
        def profiles = (options =~ /(?:^|\s)-Dspring\.profiles\.active=([^\s]+)/).collect { it[1] }
        require(profiles == [plan.environment], '镜像内的 Spring profile 与目标环境不符')
        return image
    }

    void build() {
        def data = read(record)
        checkContext(data.inputs)
        if (data.localId || data.imageId) { local(data); return }
        require(inspect(plan.reference, true) == null, '本地目标标签已存在且无匹配构建记录')
        def pull = requiresBasePull() ? ['--pull'] : []
        Path iid = directory.resolve('.iid-' + UUID.randomUUID())
        try {
            command('buildx 构建服务镜像', ['buildx','build','--provenance=false'] + pull + ['--platform',plan.platform,'--load','--iidfile',iid,
                    '-t',plan.reference,context])
            data.localId = Files.readString(iid).trim()
            def actual = local(data)
            // 无注解时等导出校验后再记配置摘要，不能把本机清单 ID 当成配置 ID。
            data.imageId = actual.Descriptor?.annotations?.get('config.digest')
            data.actualPlatform = "${actual.Os}/${actual.Architecture}".toString()
            write(record, data)
        } finally {
            Files.deleteIfExists(iid)
        }
    }

    /** 工具和服务共用本机身份校验。旧版失败的首次导出可能把 localId 暂记为了 imageId。 */
    void verifyLocalArchive(Path tar, Map data, Map image, String reference, String jarSha) {
        String configId = ImageArchive.verifyLocal(tar, reference, image.Id, plan.platform,
                image.Descriptor?.annotations?.get('config.digest'), jarSha, image.RootFS.Layers as List)
        boolean pending = !data.tarSha256 && !data.pushStatus && !data.repoDigest
        if (!pending || (data.imageId != null && data.imageId != data.localId))
            require(data.imageId == configId, '镜像配置摘要与批次记录不符')
        data.imageId = configId
    }

    private void inspectArchive(Path tar, Map data) {
        verifyLocalArchive(tar, data, local(data), plan.reference, data.inputs.jarSha256)
    }

    private Path exportArchive(Map data) {
        local(data)
        def temp = Files.createTempFile(directory, '.image-', '.tmp')
        try {
            command('导出镜像', ['image','save','--output',temp,plan.reference])
            inspectArchive(temp, data)
            return temp
        } catch (Exception e) {
            Files.deleteIfExists(temp)
            throw e
        }
    }

    void save() {
        def data = read(record)
        Path target = directory.resolve("ingot-${plan.service}.tar")
        if (data.tarSha256 || Files.exists(target)) {
            require(data.tarSha256 && Files.isRegularFile(target) && sha(target) == data.tarSha256, '已有 TAR 无法核实')
            inspectArchive(target, data)
            return
        }
        Path temp = exportArchive(data)
        try {
            data.tarSha256 = sha(temp)
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE)
            data.tar = target.fileName.toString()
            write(record, data)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    void verify() {
        def data = read(record)
        checkContext(data.inputs)
        if (data.tarSha256) {
            Path tar = directory.resolve("ingot-${plan.service}.tar")
            require(sha(tar) == data.tarSha256, '推送前 TAR 校验失败')
            inspectArchive(tar, data)
        } else {
            Files.delete(exportArchive(data))
            write(record, data)
        }
    }

    private Map remoteManifest(String ref) {
        return new JsonSlurper().parseText(command('读取仓库清单', ['buildx','imagetools','inspect','--raw',ref])) as Map
    }

    String remoteDigest(Map data, String reference = plan.reference) {
        def info = commands.run(module.rootDir, [docker,'buildx','imagetools','inspect',reference])
        if (info.code != 0) {
            require((info.err =~ /(?i)(manifest unknown|name unknown|: not found)\s*$/).find(), '无法核实仓库标签状态')
            require(!data.repoDigest, '已记录的远端制品丢失')
            return null
        }
        String digest = info.out.readLines().find { it.startsWith('Digest:') }?.substring('Digest:'.size())?.trim()
        require(digest ==~ /sha256:[0-9a-f]{64}/, '仓库未返回清单摘要')
        String pinned = reference.substring(0, reference.lastIndexOf(':')) + '@' + digest
        require(!data.repoDigest || data.repoDigest == pinned, '仓库摘要与原记录不符')
        require(remoteManifest(pinned).config?.digest == data.imageId, '远端标签指向不同或无法核实的镜像')
        return pinned
    }

    void login() {
        def ext = module.extensions.getByName('ingotAssemble').docker
        if (plan.registry != ext.registry) return
        def username = module.providers.gradleProperty('JY_DOCKER_REGISTRY_USERNAME').orNull
        def password = module.providers.gradleProperty('JY_DOCKER_REGISTRY_PASSWORD').orNull
        if (!username && !password) return
        require(username && password, '仓库用户名和密码必须成对提供')
        require(commands.run(module.rootDir, [docker, 'login', '--username', username, '--password-stdin', plan.registry],
                (password + '\n').getBytes('UTF-8')).code == 0, '仓库认证失败')
    }

    void preflightPush() {
        def data = read(record)
        local(data)
        remoteDigest(data)
    }

    void push() {
        def data = read(record)
        local(data)
        pushRecord(record, data, plan.reference)
    }

    /** 业务及部署工具在本地身份通过核验后使用相同的仓库冲突检查与重试记录。 */
    void pushRecord(Path destination, Map data, String reference) {
        String pinned = remoteDigest(data, reference)
        if (!pinned) {
            data.pushStatus = 'started'
            write(destination, data)
            command('推送镜像', ['push', reference])
            pinned = remoteDigest(data, reference)
            require(pinned != null, '推送后仓库未返回可核实的制品')
        }
        data.repoDigest = pinned
        data.pushStatus = 'verified'
        write(destination, data)
    }
}
