package com.ingot.plugin.assemble

import com.ingot.declarations.Workspace
import com.ingot.plugin.assemble.utils.Utils
import org.gradle.api.Project
import org.gradle.api.execution.TaskExecutionGraph

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

import static com.ingot.plugin.assemble.ImageFiles.*

/** 一次调用共享来源、构建编号、服务映射及推送前的整批核对。 */
class ImageSession {
    final ImageFiles commands
    final Project root
    final def locks
    final Map<String, Project> modules = new TreeMap<>()
    final Map<String, Map> operations = [:]
    final Map<String, ServiceImage> images = [:]
    private final Set<String> verified = Collections.synchronizedSet(new HashSet<String>())
    private List<Map> pushing = []
    private boolean pushReady
    private Map local
    private Path envRoot
    private final Map<String, Map> releases = [:]
    private String batchId
    private Instant started
    private Map origin

    ImageSession(Project root) {
        this.root = root
        commands = root.objects.newInstance(ImageFiles)
        locks = root.gradle.sharedServices.registerIfAbsent('ingotImageLocks', ImageLocks) {}
    }

    private static <T> T settings(Closure<T> action) {
        try {
            return action()
        } catch (IllegalArgumentException e) {
            require(false, e.message)
        }
    }

    private Path repo() { root.rootDir.canonicalFile.toPath() }

    /** 仓库根 local.gradle 的本机位置，文件可以不存在。 */
    Map localSettings() {
        if (local == null) local = settings { Workspace.local(repo()) }
        return local
    }

    /** TEST 和 PROD 所在的环境根目录。 */
    Path environmentRoot() {
        require(!root.hasProperty('ingotEnvDir'), '-PingotEnvDir 已停用。请改用 -PingotEnvRoot=<环境根目录>，其下固定 test、prod 子目录')
        if (envRoot == null) {
            envRoot = settings {
                Workspace.environmentRoot(repo(), root.findProperty(Workspace.PROPERTY) as String, System.getenv(), localSettings()).path()
            }
        }
        return envRoot
    }

    Path environmentFile(String env) {
        Workspace.environmentFile(repo(), env, env == 'dev' ? null : environmentRoot())
    }

    /** 该环境 env.gradle 的 release 分组。文件不存在时为空，全部使用缺省值。 */
    Map release(String env) {
        if (!releases.containsKey(env)) {
            Path file = environmentFile(env)
            releases[env] = settings { Workspace.release(env, file) }
            root.logger.lifecycle("${env.toUpperCase(Locale.ROOT)} 发布选项 ${Files.exists(file) ? file : '使用缺省值（未找到 ' + file + '）'}")
        }
        return releases[env]
    }

    /** 任一服务模块配置的 Docker 命令，供不绑定服务的镜像操作使用。 */
    String dockerCommand() {
        def module = modules.values().first()
        return Utils.resolveDockerCmd(module, module.extensions.getByName('ingotAssemble').docker.dockerCmd)
    }

    List<String> enabled(String env) {
        def mode = release(env).getOrDefault('auditMode', Workspace.DEFAULT_AUDIT_MODE)
        def configured = settings { Workspace.services(mode) }
        return modules.keySet().findAll { it in configured }.toList()
    }

    List<String> selected(String env) {
        String scope = root.findProperty('ingotServices')
        if (scope == null) return enabled(env)
        if (scope == 'none') return []
        def items = scope.split(',', -1).collect { it.trim() }
        def available = enabled(env)
        require(items.every { it in available } && items.unique(false).size() == items.size(),
                "ingotServices 含空项、未启用或重复服务。可选 ${available}")
        return items.sort()
    }

    void registerRootTasks() {
        ServiceImages.ENVIRONMENTS.each { env ->
            String suffix = env.capitalize()
            ['Build', 'Save', 'Push'].each { action ->
                root.tasks.register("ingot${action}${suffix}") {
                    // 推送是常用入口。构建和导出由推送、交付自动带上，不占常用分组。
                    if (action == 'Push') group = 'ingot'
                    description = action == 'Push' ? "构建并推送所选服务的 ${suffix} 镜像" : "对选定服务执行 docker${action}${suffix}"
                    dependsOn { selected(env).collect { modules[it].tasks.named("docker${action}${suffix}") } }
                }
            }
        }
        // 所有入图的核验先于任一推送。--continue 或 -x 下另由执行期屏障核对。
        def checks = operations.findAll { path, op -> op.step == 'verify' }.keySet()
        operations.findAll { path, op -> op.step == 'push' }.each { path, op ->
            modules[op.service].tasks.named(path.tokenize(':').last()).configure { mustRunAfter checks }
        }
    }

    private static String segment(Object text, String field) {
        require(text instanceof String && text ==~ /[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}/ &&
                !text.endsWith('.') && !(text ==~ /(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\..*)?/),
                "${field} 须为可移植的单段标识")
        return text
    }

    private static String platform(Object value) {
        require(value in ['linux/amd64', 'linux/arm64'], '目标平台仅支持 linux/amd64 或 linux/arm64')
        return value
    }

    private Map source(boolean prod) {
        File cwd = root.rootDir
        String commit = commands.checked(cwd, ['git','rev-parse','--verify','HEAD'], '读取 Git 提交')
        require(commit ==~ /[a-f0-9]{40}|[a-f0-9]{64}/, 'Git 提交无效')
        boolean dirty = !commands.checked(cwd, ['git','status','--porcelain=v1','-z','--untracked-files=all'], '核对工作区').empty
        require(!prod || !dirty, 'PROD 源码构建需要干净的 Git 检出')
        String ciTag = System.getenv('CI_COMMIT_TAG')
        if (ciTag) {
            def declared = new Properties()
            root.file('gradle.properties').withInputStream { declared.load(it) }
            String version = root.version.toString()
            require(ciTag in [version, "v${version}".toString()] && version == declared.getProperty('MODULE_VERSION'),
                    'CI_COMMIT_TAG 与检出版本不匹配')
            require(commands.checked(cwd, ['git','rev-parse','--verify',"refs/tags/${ciTag}^{commit}"], '核对 Git 标签') == commit,
                    'CI_COMMIT_TAG 未指向当前提交')
        }
        return [commit: commit, dirty: dirty]
    }

    Path outputPath() {
        Path output = settings {
            Workspace.output(repo(), root.hasProperty('ingotOutputDir') ? root.property('ingotOutputDir') : null, localSettings())
        }
        Path envs = environmentRoot()
        require(!output.startsWith(envs) && !envs.startsWith(output), '环境根目录与发布输出重叠')
        return output
    }

    private static String registryHost(Object value) {
        require(value instanceof String && value ==~ /[a-z0-9][a-z0-9.-]*(:[0-9]{1,5})?/ &&
                (value.contains('.') || value.contains(':') || value == 'localhost'), 'ingotRegistry 需要仓库主机名，可带端口')
        return value
    }

    private static String automatic(Instant now) {
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(now) +
                '-' + UUID.randomUUID().toString().substring(0, 8)
    }

    private Map resolve(String service, String env, String id, Map origin) {
        def module = modules[service]
        def ext = module.extensions.getByName('ingotAssemble')
        def docker = ext.docker
        def config = docker.envs[env]
        Map prefs = release(env)
        def candidates = [
            ("ingotPlatform.${service}".toString()): root.findProperty("ingotPlatform.${service}"),
            ("env.gradle release.platforms.${service}".toString()): prefs['platforms.' + service],
            '模块环境':config?.platform, '模块默认':docker.configuredPlatform, 'ingotPlatform':root.findProperty('ingotPlatform'),
            'env.gradle release.platform':prefs['platform'], '公共默认':ext.defaultPlatform, '插件默认':'linux/amd64'
        ]
        def choice = candidates.find { it.value != null }
        def target = platform(choice.value)
        String registry = registryHost([root.findProperty('ingotRegistry'), prefs['registry'], config?.registry, docker.registry].find { it != null })
        String name = config?.name ?: "ingot/${service}"
        require(name ==~ /[a-z0-9]+([._-][a-z0-9]+)*(\/[a-z0-9]+([._-][a-z0-9]+)*)+/, '镜像仓库路径无效')
        String version = segment(module.version.toString(), '服务版本')
        String tag = segment("${version}-${env}-${target.split('/')[1]}-${id}".toString(), '镜像标签')
        root.logger.lifecycle("镜像 ${service} ${env} ${target}（${choice.key}） ${registry}/${name}:${tag}")
        return [service:service, environment:env, rootVersion:segment(root.version.toString(), '整包版本'),
                serviceVersion:version, buildId:id, platform:target, registry:registry, tag:tag,
                reference:"${registry}/${name}:${tag}".toString()] + origin
    }

    void prepare(TaskExecutionGraph graph) {
        def active = graph.allTasks.collect { operations[it.path] }.findAll()
        ServiceImages.ENVIRONMENTS.each { env ->
            ['Build', 'Save', 'Push'].each { action ->
                if (graph.hasTask(":ingot${action}${env.capitalize()}")) {
                    require(selected(env).every { service -> active.any { it.service == service && it.env == env &&
                            it.step == action.toLowerCase(Locale.ROOT) } }, '根镜像入口不能排除选定服务')
                }
            }
        }
        if (!active) return
        root.providers.gradlePropertiesPrefixedBy('ingotPlatform.').get().keySet().each {
            require(modules.containsKey(it.substring('ingotPlatform.'.size())), 'ingotPlatform 指定了未知服务')
            platform(root.findProperty(it))
        }
        if (root.hasProperty('ingotPlatform')) platform(root.findProperty('ingotPlatform'))
        def now = Instant.now()
        String id = segment(root.hasProperty('ingotBuildId') ? root.property('ingotBuildId') : automatic(now), 'ingotBuildId')
        Path output = outputPath()
        boolean dry = root.gradle.startParameter.dryRun
        if (!dry) locks.get().lock(root.rootDir.toPath().resolve('.gradle/ingot-images.lock'))
        Map origin = source(active.any { it.env == 'prod' } && !dry)
        batchId = id
        started = now
        this.origin = origin
        // 禁止 -x 在镜像任务图中绕过本次 JAR、构建或核验依赖。
        active.each { op ->
            Project module = modules[op.service]
            String suffix = op.env.capitalize()
            def archive = module.tasks.findByName('bootJar')
            if (!archive?.enabled) archive = module.tasks.findByName('jar')
            def required = [stage:['ingotAssemble', archive?.name], build:['shiftDockerfile' + suffix],
                            save:['dockerBuild' + suffix], verify:['dockerBuild' + suffix], push:['dockerVerify' + suffix]]
            require(required[op.step].every { it && graph.hasTask(module.path + ':' + it) }, '镜像入口不能排除本次装配或核验任务')
        }
        pushing = active.findAll { it.step == 'push' }
        active.groupBy { it.env }.each { env, ops ->
            def services = ops.collect { it.service }.unique().sort()
            List<String> explicit = root.hasProperty('ingotServices') ? selected(env) : null
            require(enabled(env).containsAll(services), '所选镜像与环境审计模式不符')
            require(explicit == null || explicit == services, '模块镜像入口与 ingotServices 范围冲突')
            release(env).findAll { k,v -> k.startsWith('platforms.') }.each { k,v ->
                require(modules.containsKey(k.substring('platforms.'.size())), 'env.gradle 的平台映射含未知服务')
            }
            immutable(env, ops.any { it.step == 'push' })
            def plans = services.collect { resolve(it, env, id, origin) }
            require(plans*.reference.toSet().size() == plans.size(), '服务镜像引用重复')
            String mapping = plans.collect { "${it.service}=${it.platform}" }.join('\n')
            String platformId = plans*.platform.unique(false).size() == 1 ? plans.first().platform.split('/')[1] :
                    'mixed-' + MessageDigest.getInstance('SHA-256').digest(mapping.getBytes('UTF-8')).encodeHex().toString().take(16)
            if (dry) return
            Path batch = output.resolve(".work/${env}/${id}")
            require(batch.toFile().canonicalFile.toPath() == batch, '发布批次路径含链接')
            locks.get().lock(batch.resolve('batch.lock'))
            Path file = batch.resolve('plan.json')
            Map plan = [schema:1, platformId:platformId, images:plans]
            if (Files.exists(file)) {
                def previous = read(file)
                require(previous.findAll { k,v -> k != 'createdAt' } == plan, '构建编号已由不同来源、版本、范围或平台占用')
            } else write(file, plan + [createdAt:now.toString()])
            plans.each { entry ->
                // 多个检出和输出目录可能共享同一 Docker daemon 的标签。
                String lockId = MessageDigest.getInstance('SHA-256').digest(entry.reference.getBytes('UTF-8')).encodeHex().toString()
                locks.get().lock(Path.of(System.getProperty('user.home'), '.gradle', 'ingot-image-locks', lockId))
                def module = modules[entry.service]
                def ext = module.extensions.getByName('ingotAssemble')
                Path dir = batch.resolve("${entry.rootVersion}/${entry.service}/${entry.platform.split('/')[1]}")
                require(dir.toFile().canonicalFile.toPath() == dir, '服务输出路径含链接')
                Files.createDirectories(dir)
                def image = new ServiceImage(module, entry, dir, commands, Utils.resolveDockerCmd(module, ext.docker.dockerCmd))
                def envConfig = ext.docker.envs[env]
                image.dockerfile = module.file(envConfig?.dockerfileDir ?: "src/main/docker/${env}").toPath().resolve('Dockerfile')
                images[env + '/' + entry.service] = image
                module.tasks.named('ingotAssemble').get().useArchiveInPlace = true
            }
            root.logger.lifecycle("镜像批次 ${file}")
        }
    }

    private void immutable(String env, boolean pushing) {
        def policy = root.hasProperty('ingotImmutableTags') ? root.property('ingotImmutableTags') : release(env)['immutableTags']
        require(policy == null || policy.toString() in ['true', 'false'], 'immutableTags 必须为 true 或 false')
        if (pushing) require(policy?.toString() == 'true', '推送需要已启用标签不可变保护的仓库，请在该环境 env.gradle 的 release 中配置 immutableTags = true')
    }

    /**
     * 不含服务的交付没有镜像任务入图。这里补上构建编号、来源和批次记录，
     * 并返回一个只用于部署工具镜像的宿主。
     */
    ServiceImage toolHost(String env, boolean online) {
        boolean dry = root.gradle.startParameter.dryRun
        if (batchId == null) {
            started = Instant.now()
            batchId = segment(root.hasProperty('ingotBuildId') ? root.property('ingotBuildId') : automatic(started), 'ingotBuildId')
            if (!dry) locks.get().lock(root.rootDir.toPath().resolve('.gradle/ingot-images.lock'))
            origin = source(false)
        }
        require(env != 'prod' || dry || !origin.dirty, 'PROD 源码构建需要干净的 Git 检出')
        immutable(env, online)
        Map prefs = release(env)
        def module = modules.values().first()
        def docker = module.extensions.getByName('ingotAssemble').docker
        String target = platform([root.findProperty('ingotPlatform'), prefs['platform'], 'linux/amd64'].find { it != null })
        String registry = registryHost([root.findProperty('ingotRegistry'), prefs['registry'], docker.registry].find { it != null })
        String version = segment(root.version.toString(), '整包版本')
        String arch = target.split('/')[1]
        Path batch = outputPath().resolve(".work/${env}/${batchId}")
        require(batch.toFile().canonicalFile.toPath() == batch, '发布批次路径含链接')
        locks.get().lock(batch.resolve('batch.lock'))
        Path file = batch.resolve('plan.json')
        Map plan = [schema:1, platformId:arch, images:[]]
        if (Files.exists(file)) {
            require(read(file).findAll { k,v -> k != 'createdAt' } == plan, '构建编号已由不同来源、版本、范围或平台占用')
        } else write(file, plan + [createdAt:started.toString()])
        Map entry = [service:'tools', environment:env, rootVersion:version, serviceVersion:version, buildId:batchId,
                     platform:target, registry:registry, tag:"${version}-${env}-${arch}-${batchId}".toString(),
                     reference:"${registry}/ingot/deploy-tools:${version}-${env}-${arch}-${batchId}".toString()] + origin
        root.logger.lifecycle("镜像批次 ${file}（不含服务，${target}）")
        return new ServiceImage(module, entry, batch.resolve('tools'), commands, dockerCommand())
    }

    void execute(String service, String env, String step) {
        String key = env + '/' + service
        ServiceImage image = images[key]
        switch (step) {
            case 'stage':
                if (!image.plan.dirty) {
                    require(source(false) == [commit:image.plan.commit, dirty:false], '构建期间 Git 来源变化，请使用干净检出或新的构建编号')
                }
                image.stage()
                break
            case 'build': image.build(); break
            case 'save': image.save(); break
            case 'verify': image.verify(); verified.add(key); break
            case 'push': beforePush(); image.push(); break
        }
    }

    void verifyRecorded(Path path, Map record, String profile = null, String jarHash = null) {
        ImageArchive.verifyRecorded(path, record.reference, record.imageId, record.platform, profile, jarHash)
    }

    /** 组件清单内的上游镜像：核对身份、平台、层摘要和归档结构，不扫描层内文件。 */
    void verifyUpstream(Path path, Map record) {
        ImageArchive.verifyUpstream(path, record.reference, record.imageId, record.platform)
    }

    void scanPublic(Path path, String name) {
        ImageArchive.scanPublic(path, name)
    }

    private synchronized void beforePush() {
        if (pushReady) return
        Set<String> loggedIn = []
        pushing.each {
            String key = it.env + '/' + it.service
            require(verified.contains(key), '整批镜像尚未全部通过内容核验，停止推送')
            def image = images[key]
            if (loggedIn.add(image.plan.registry)) image.login()
            image.preflightPush()
        }
        pushReady = true
    }
}
