package com.ingot.plugin.assemble

import com.ingot.declarations.LiteralDeclarations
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

    ImageSession(Project root) {
        this.root = root
        commands = root.objects.newInstance(ImageFiles)
        locks = root.gradle.sharedServices.registerIfAbsent('ingotImageLocks', ImageLocks) {}
    }

    List<String> selected() {
        String scope = root.findProperty('ingotServices')
        if (scope == null) return modules.keySet().toList()
        def items = scope.split(',', -1).collect { it.trim() }
        require(items.every { modules.containsKey(it) } && items.unique(false).size() == items.size(),
                "ingotServices 含空项、未知或重复服务。可选 ${modules.keySet()}")
        return items.sort()
    }

    void registerRootTasks() {
        ServiceImages.ENVIRONMENTS.each { env ->
            String suffix = env.capitalize()
            ['Build', 'Save', 'Push'].each { action ->
                root.tasks.register("ingot${action}${suffix}") {
                    group = 'ingot'
                    description = "对选定服务执行 docker${action}${suffix}"
                    dependsOn { selected().collect { modules[it].tasks.named("docker${action}${suffix}") } }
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

    Path outputPath(Map prefs) {
        def dir = { value ->
            require(value instanceof String && !value.isBlank(), '本机目录必须为非空路径')
            Path path = Path.of(value)
            require(path.root == null || path.absolute, '目录必须是绝对路径或相对于检出的路径')
            root.rootDir.toPath().resolve(path).toFile().canonicalFile.toPath()
        }
        Path output = dir(root.hasProperty('ingotOutputDir') ? root.property('ingotOutputDir') : prefs.getOrDefault('ingotRelease.output.directory', 'output/releases'))
        Path repo = root.rootDir.canonicalFile.toPath()
        require(!repo.startsWith(output), '发布输出不能是检出根或其父目录')
        ['.git', '.gradle', 'services-env'].each {
            require(!output.startsWith(repo.resolve(it)), '发布输出与仓库内部状态或环境材料重叠')
        }
        ['test', 'prod'].each { env ->
            def value = System.getenv("INGOT_${env.toUpperCase(Locale.ROOT)}_ENV_DIR")
            if (value == null) value = prefs["ingotRelease.environments.${env}.directory"]
            if (value != null) {
                Path privateDir = dir(value)
                require(!output.startsWith(privateDir) && !privateDir.startsWith(output), '环境目录与发布输出重叠')
            }
        }
        return output
    }

    private Map resolve(String service, String env, Map prefs, String id, Map origin) {
        def module = modules[service]
        def ext = module.extensions.getByName('ingotAssemble')
        def docker = ext.docker
        def config = docker.envs[env]
        String prefix = "ingotRelease.environments.${env}."
        def candidates = [
            ("ingotPlatform.${service}".toString()): root.findProperty("ingotPlatform.${service}"),
            ("local.gradle ${env}.platforms.${service}".toString()): prefs[prefix + 'platforms.' + service],
            '模块环境':config?.platform, '模块默认':docker.configuredPlatform, 'ingotPlatform':root.findProperty('ingotPlatform'),
            'local.gradle platform':prefs[prefix + 'platform'], '公共默认':ext.defaultPlatform, '插件默认':'linux/amd64'
        ]
        def choice = candidates.find { it.value != null }
        def target = platform(choice.value)
        String registry = [root.findProperty('ingotRegistry'), prefs[prefix + 'registry'], config?.registry, docker.registry].find { it != null }
        require(registry ==~ /[a-z0-9][a-z0-9.-]*(:[0-9]{1,5})?/ && (registry.contains('.') || registry.contains(':') || registry == 'localhost'),
                'ingotRegistry 需要仓库主机名，可带端口')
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
                    require(selected().every { service -> active.any { it.service == service && it.env == env &&
                            it.step == action.toLowerCase(Locale.ROOT) } }, '根镜像入口不能排除选定服务')
                }
            }
        }
        if (!active) return
        List<String> explicit = root.hasProperty('ingotServices') ? selected() : null
        def settings = root.file('local.gradle')
        require(!Files.isSymbolicLink(settings.toPath()), 'local.gradle 不可为链接')
        Map prefs = settings.exists() ? LiteralDeclarations.release(settings.getText('UTF-8')) : [:]
        root.providers.gradlePropertiesPrefixedBy('ingotPlatform.').get().keySet().each {
            require(modules.containsKey(it.substring('ingotPlatform.'.size())), 'ingotPlatform 指定了未知服务')
            platform(root.findProperty(it))
        }
        if (root.hasProperty('ingotPlatform')) platform(root.findProperty('ingotPlatform'))
        def now = Instant.now()
        String automatic = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(now) +
                '-' + UUID.randomUUID().toString().substring(0, 8)
        String id = segment(root.hasProperty('ingotBuildId') ? root.property('ingotBuildId') : automatic, 'ingotBuildId')
        Path output = outputPath(prefs)
        boolean dry = root.gradle.startParameter.dryRun
        if (!dry) locks.get().lock(root.rootDir.toPath().resolve('.gradle/ingot-images.lock'))
        Map origin = source(active.any { it.env == 'prod' } && !dry)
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
            require(explicit == null || explicit == services, '模块镜像入口与 ingotServices 范围冲突')
            String prefix = "ingotRelease.environments.${env}.platforms."
            prefs.findAll { k,v -> k.startsWith(prefix) }.each { k,v ->
                require(modules.containsKey(k.substring(prefix.size())), 'local.gradle 的平台映射含未知服务')
                platform(v)
            }
            def policy = root.hasProperty('ingotImmutableTags') ? root.property('ingotImmutableTags') :
                    prefs["ingotRelease.environments.${env}.immutableTags"]
            require(policy == null || policy.toString() in ['true', 'false'], 'immutableTags 必须为 true 或 false')
            if (ops.any { it.step == 'push' }) {
                require(policy?.toString() == 'true', '推送需要已启用标签不可变保护的仓库，请配置 immutableTags')
            }
            def plans = services.collect { resolve(it, env, prefs, id, origin) }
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
