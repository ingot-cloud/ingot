package com.ingot.release

import org.gradle.api.Project
import java.nio.file.*
import java.time.Instant
import static com.ingot.release.ReleaseArchive.*

/** 一个调用范围内的标准包及客户包，公共载荷和受控输入在镜像任务前固定。 */
class ReleaseJob {
    final Project root
    final String env, suffix
    final Path repo
    private ReleaseOptions resolved
    List actions = []
    boolean ready
    Path temp, output
    List services, images, platforms
    String transport
    Map choices, compatibility, components, protection, reused
    Map bases = [:]
    ToolImages tools
    Process exporter
    /** 不含服务的交付由它提供构建编号、来源和工具镜像的平台。 */
    def host

    ReleaseJob(Project root, String env) {
        this.root = root
        this.env = env
        suffix = env.capitalize()
        repo = root.rootDir.canonicalFile.toPath()
    }

    ReleaseOptions getOptions() {
        if (resolved == null) resolved = new ReleaseOptions(root, env)
        return resolved
    }

    String scope(List services) {
        if (!services) return 'components'
        services == com.ingot.declarations.Workspace.services(options.auditMode).sort(false) ? 'full' : 'update-' + services.join('-')
    }

    private static String platformId(List rows, String fallback = null) {
        def platforms = rows*.platform.unique(false)
        if (!platforms && fallback) return fallback.tokenize('/').last()
        if (platforms.size() == 1) return platforms[0].tokenize('/').last()
        String mapping = rows.collect { "${it.service}=${it.platform}" }.join('\n')
        return 'mixed-' + sha(mapping.getBytes('UTF-8')).take(16)
    }

    private static String bootstrap(List rows) {
        rows.collect { r -> [r.platform,r.imageId,r.repoDigest ?: r.reference,r.file ?: '-',r.sha256 ?: '-'].join('\t') + '\n' }.join('')
    }

    private static void verifyReference(Path root, Map row, String path) {
        check(row.manifest == path, '在线仓库证据路径错误')
        Path raw = root.resolve(path)
        check(sha(raw) == row.repoDigest.tokenize(':').last() && read(raw).config?.digest == row.imageId,
                '仓库 manifest 与摘要或镜像 ID 不符')
    }

    void captureReference(Path root, Map row, String path, String docker) {
        row.manifest = path
        options.session.commands.captureManifest(repo.toFile(),docker,row.repoDigest,root.resolve(path))
        verifyReference(root,row,path)
    }

    private void validateImage(Map m, Map r, String version, String file, String jar) {
        String arch = r.platform.tokenize('/').last()
        String tag = ":${version}-${env}-${arch}-${m.buildId}"
        check(r.platform in ['linux/arm64','linux/amd64'] && r.imageId ==~ /sha256:[0-9a-f]{64}/ &&
                r.reference ==~ /[a-z0-9.:-]+\/[a-z0-9._\/-]+:[A-Za-z0-9._-]+/ && r.reference.endsWith(tag), '包内镜像平台、标签或身份不符')
        if (m.transport == 'offline') {
            check(r.file == file && m.files[file]?.sha256 == r.sha256 && !r.repoDigest, '离线镜像文件与记录不符')
            options.session.verifyRecorded(reused.root.resolve(file), r, jar ? env : null, jar)
        } else {
            String prefix = r.reference.substring(0,r.reference.lastIndexOf(':')) + '@'
            check(!r.file && !r.sha256 && r.repoDigest instanceof String && r.repoDigest.startsWith(prefix) &&
                    r.repoDigest.substring(prefix.size()) ==~ /sha256:[a-f0-9]{64}/, '在线镜像缺少对应仓库摘要')
            verifyReference(reused.root, r, jar ? "references/${r.service}.json" : "references/tools-${arch}.json")
        }
    }

    private void validateReuse() {
        Map m = reused.manifest
        check(m.environment == env && m.profile == env && m.transport in ['offline','online'] &&
                m.mode == m.transport.toUpperCase(Locale.ROOT) && m.dirty instanceof Boolean && (env != 'prod' || !m.dirty) &&
                m.commit ==~ /[a-f0-9]{40}|[a-f0-9]{64}/, '已有包环境、来源或交付方式不符')
        Instant.parse(m.createdAt)
        check(m.environmentMaterial?.state == 'external' && m.components instanceof Map &&
                m.components.values().every { it.state == 'external' }, '已有标准包含客户材料声明')
        List rows = m.services
        def original = rows*.service
        check(m.getOrDefault('auditMode', 'LOCAL') == options.auditMode, '已有包与目标环境的审计模式不一致')
        check(original && original == original.unique(false).sort(false) && options.session.enabled(env).containsAll(original) &&
                (!services || original == services) && m.scope == scope(original) && m.platformId == platformId(rows), '已有包范围或平台映射不符')
        services = original
        check(!root.hasProperty('ingotBuildId') || root.property('ingotBuildId') == m.buildId, '已有包构建编号冲突')
        def overrides = root.providers.gradlePropertiesPrefixedBy('ingotPlatform.').get()
        check(com.ingot.declarations.Workspace.SERVICES.containsAll(overrides.keySet().collect { it.substring('ingotPlatform.'.size()) }), '未知的平台覆盖服务')
        rows.each { r ->
            String target = overrides["ingotPlatform.${r.service}".toString()] ?: options.local('platforms.' + r.service) ?:
                    root.findProperty('ingotPlatform') ?: options.local('platform')
            check(!target || target == r.platform, '已有包与显式目标平台冲突')
            check(r.actualPlatform == r.platform && r.jarSha256 ==~ /[a-f0-9]{64}/ &&
                    r.dockerfileSha256 ==~ /[a-f0-9]{64}/, '服务装配身份缺失')
            validateImage(m, r, segment(r.version), "images/ingot-${r.service}.tar", r.jarSha256)
        }
        def platforms = rows*.platform.unique(false).sort(false)
        check(m.tools*.platform == platforms, '工具架构与服务清单不符')
        m.tools.each { r ->
            check(r.versions instanceof Map && r.recipeSha256 ==~ /[a-f0-9]{64}/, '工具身份缺失')
            String f = platforms.size() == 1 ? 'images/ingot-deploy-tools.tar' : "images/${r.platform.tokenize('/').last()}/ingot-deploy-tools.tar"
            validateImage(m, r, m.version, f, null)
        }
        check((rows + m.tools)*.reference.toSet().size() == rows.size() + m.tools.size(), '镜像引用重复')
        def imageFiles = (rows + m.tools).collect { it.file }.findAll().toSet()
        check(m.files.keySet().findAll { it.startsWith('images/') }.toSet() == imageFiles &&
                !m.files.keySet().any { 'field-keys' in it.tokenize('/') || it.tokenize('/')[0] in ['protected','frontend','middleware','provenance'] ||
                        (m.scope != 'full' && it.startsWith('databases/init/')) }, '标准包载荷与范围不符')
        check(m.files.keySet().containsAll(['README.md','deploy.sh','tools.tsv','nacos/requirements.json','docs/operations.md']) &&
                Files.readString(reused.root.resolve('tools.tsv')) == bootstrap(m.tools), '标准包缺少引导材料或工具记录不符')
        m.files.keySet().findAll { !(it in imageFiles) }.each { options.session.scanPublic(reused.root.resolve(it),it) }
    }

    void prepare(ReleaseWork work) {
        if (!actions) return
        temp = work.temp()
        output = options.session.outputPath()
        def materials = new ReleaseMaterials(this)
        boolean delivering = 'Deliver' in actions
        boolean reuse = delivering && options.delivery().mode == 'REUSE'
        services = options.scope(reuse)
        if (!reuse && !services) {
            check(delivering, '不带服务时只能执行交付任务，且至少选择一项中间件或前端')
            check(options.option('ingotIncludeEnvironment','delivery.includeEnvironment',false).toString() != 'true',
                    '不带服务的交付不包含环境材料，请关闭 includeEnvironment')
        }
        choices = delivering ? options.customer() : [:]
        def extras = Files.createDirectory(temp.resolve('extras'))
        transport = choices.mode == 'ONLINE' ? 'online' : 'offline'
        if (reuse) {
            reused = unpack(choices.base, choices.digest, temp)
            validateReuse()
            if (choices.protect && fieldServices()) {
                check(reused.manifest.tools.every { it.versions.fieldKeys == 1 },
                        '已有工具不支持字段密钥交付，请用当前版本重新生成标准包')
            }
            transport = reused.manifest.transport
            platforms = reused.manifest.tools*.platform
        } else {
            images = services.collect { options.session.images[env + '/' + it] }
            check(images.every { it != null }, '缺少所选模块的镜像计划')
            if (!services) {
                check(choices.middleware || choices.platformDist || choices.tenantDist,
                        '不带服务时只能执行交付任务，且至少选择一项中间件或前端')
                host = options.session.toolHost(env, 'Publish' in actions)
            }
            platforms = services ? images*.plan*.platform.unique(false).sort(false) : [host.plan.platform]
            compatibility = materials.standard(Files.createDirectory(temp.resolve('public')), services)
        }
        if (choices) {
            components = materials.frontend(extras, choices)
            if (choices.protect) startExporter(work)
        }
        def ends = components?.findAll { k,v -> v.state == 'included' }?.keySet() ?: []
        root.logger.lifecycle("交付预检 ${env} ${scope(services)} 审计 ${options.auditMode} ${platforms}，方式 ${choices.mode ?: actions}，交付 ${transport}，来源 ${reuse ? '可信标准包' : '本次检出'}，服务 ${services}，中间件 ${choices.middleware ?: []}，前端 ${ends}，推送 ${'Publish' in actions}")
        if (!delivering || !options.exported()) finishPreparation()
    }

    /** 独立执行时按配置导出，交付时按预检确定的实际平台导出一次。 */
    void exportMiddleware() {
        def exporter = new MiddlewareExport(this)
        if (!('Deliver' in actions)) {
            exporter.run()
            return
        }
        check(platforms && choices, '中间件导出需要先完成交付预检')
        exporter.run(platforms)
        finishPreparation()
    }

    private void finishPreparation() {
        if (choices) new ReleaseMaterials(this).middleware(temp.resolve('extras'), choices, platforms, transport, components)
        if (!reused) {
            tools = new ToolImages(this)
            tools.prepare(images ?: [host], 'Publish' in actions)
        }
        ready = true
    }

    private Map plan() { images ? images.first().plan : host.plan }

    private List fieldServices() {
        services.findAll { it in ['iam', 'member'] }.sort(false)
    }

    private void startExporter(ReleaseWork work) {
        def libs = root.gradle.includedBuild('ingot-environment-plugin').projectDir.toPath().resolve('cli/build/install/cli/lib/*')
        def command = [Path.of(System.getProperty('java.home'),'bin','java'),'-cp',libs,'com.ingot.env.ProtectedExport',
                       repo,env,root.findProperty('ingotEnvRoot') ?: '',services.join(','),choices.age,choices.encryption,
                       choices.credential,temp.resolve('environment.tar.age'),choices.customer,choices.batch,
                       (reused?.root ?: temp.resolve('public')).resolve('nacos/requirements.json'),output,
                       reused?.manifest?.version ?: plan().rootVersion,
                       reused?.manifest?.buildId ?: plan().buildId]
        def h2 = components.platform.h2 ?: components.tenant.h2
        if (h2) command.addAll([h2.minimumGeneration, h2.rootSpkiSha256.join(',')])
        exporter = new ProcessBuilder(command.collect { it.toString() }).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        work.track(exporter)
        def signal = exporter.inputReader().readLine()
        def pattern = choices.encryption == 'PUBLIC_KEY' ? /READY [a-f0-9]{64} [a-f0-9]{64}/ : /READY [a-f0-9]{64}/
        check(signal != null && signal ==~ pattern, '受保护配置预检失败，请核对环境 Check、凭据及本机 ingot-age')
        def fields = signal.split(' ')
        protection = [state:'included', mode:choices.encryption, configVersion:fields.last(),
                      fieldKeys:fieldServices(), file:'protected/environment.tar.age']
        if (fields.length == 3) protection.recipientFingerprint = fields[1]
    }

    private static void copyTree(Path from, Path to, Collection skip = []) {
        files(from).findAll { !(it in skip) }.each { name ->
            Path target = to.resolve(name)
            Files.createDirectories(target.parent)
            // 已核验的私有快照只读使用；同一文件系统内无需再次复制大型镜像。
            try {
                Files.createLink(target, from.resolve(name))
            } catch (UnsupportedOperationException | FileSystemException unavailable) {
                copy(from.resolve(name),target)
            }
        }
    }

    private static String guide(Map m, Path dir) {
        String services = m.services.collect { "- ${it.service} ${it.version}（${it.platform}）" }.join('\n') ?: '本包不含服务。'
        String configuration = m.environmentMaterial.mode ?: 'external'
        String fieldNote = ''
        if (m.environmentMaterial.fieldKeys) {
            fieldNote = '（随密文交付字段密钥 ' + m.environmentMaterial.fieldKeys.join('、') + '，自动安装并按服务只读挂载，无需另行复制）'
        } else if (configuration == 'external' && m.services.any { it.service in ['iam','member'] }) {
            fieldNote = '（首次部署请另行准备各服务的字段密钥文件，已接管的实例升级沿用原密钥）'
        }
        String operations = m.scope == 'components' ? '''
1. 从发布方独立取得整包 SHA-256，校验原归档后解包。保留原 `.tar.gz` 供升级复验。校验和接收命令见[接收并验证归档](docs/target.md)。
2. 本包只更新所列中间件或前端，不含服务，也不需要实例配置。目标实例须已有验证过的安装，主机架构须与镜像一致。
3. 在解包根目录先运行 `./deploy.sh prepare-tools`，再执行 `check` 和 `upgrade`。已安装的服务保持原版本。
4. 看到待办时，从安装根运行 `deploy.sh status`。中间件替换按返回的计划审批后执行，见[维护手册](docs/maintenance.md)。

[操作与状态说明](docs/operations.md) · [目标机手册](docs/target.md)
'''.strip() : m.phase == 'P5' ? '''
1. 从发布方独立取得整包 SHA-256，校验原归档后解包。保留原 `.tar.gz` 供安装或升级复验。校验和接收命令见[接收并验证归档](docs/target.md)。
2. 准备与镜像架构一致的 Linux、Docker Engine 与 Compose v2。按本包配置标记准备相应文件。`external` 需要外置 `compose.env`、`runtime/` 和 `nacos/<GROUP>/`。`PUBLIC_KEY` 使用 `--identity`，`PASSPHRASE` 使用 `--passphrase-file`。
3. 在解包根目录先运行 `./deploy.sh prepare-tools`，再按[目标机手册](docs/target.md)带上本实例配置执行 `check`。首次安装用全量包执行 `install`，已有实例从新包执行 `upgrade`。
4. 看到待办时，从安装根运行 `deploy.sh status`。按返回的计划完成[数据库、Nacos、账本和业务验收](docs/maintenance.md)后重跑原命令。

[操作与状态说明](docs/operations.md) · [可选实例配置模板](services/deploy.env.example) · [账本手册](docs/ledger.md)
'''.strip() : m.phase == 'P4' ?
                '从独立可信渠道取得整包 SHA-256，核验后解包。已有基础设施的部署见[目标机手册](docs/target.md)。' :
                '本包用于验证组装和制品来源。先用独立渠道取得的 SHA-256 核对原归档，再阅读[包内操作说明](docs/operations.md)。'
        if (m.environmentMaterial.state == 'included' && Files.isRegularFile(dir.resolve('services/direct_delivery.py'))) {
            operations += '\n\n已有数据库和 Nacos 时，也可按[独立 Compose 或 Swarm 加密交付](services/README.md#加密交付)部署服务。'
        }
        return """# Ingot ${m.version} ${m.environment} 交付包

构建 ${m.buildId}，范围 ${m.scope}，审计 ${m.scope == 'components' ? '沿用实例' : m.getOrDefault('auditMode', 'LOCAL')}，方式 ${m.mode} / ${m.transport}，配置 `${configuration}`${fieldNote}。Git ${m.commit}，dirty=${m.dirty}。

## 运维开始

${operations}

## 本包服务和交付条件

${services}

组件状态为 ${m.components.collect { k,v -> "${k}=${v.state}" }.join('，')}。外部运行条件包括 ${m.externalDependencies.join('、')}。
"""
    }

    void standard(String transport) {
        check(ready && images != null && (images || host), '标准包尚未完成预检')
        Path dir = Files.createDirectory(temp.resolve('standard-' + transport))
        copyTree(temp.resolve('public'),dir)
        def rows = images.collect { image ->
            def data = read(image.record)
            def plan = image.plan
            check(data.plan == plan && data.actualPlatform == plan.platform && data.imageId ==~ /sha256:[a-f0-9]{64}/, '服务镜像与本次计划不符')
            Map row = [service:plan.service,version:plan.serviceVersion,platform:plan.platform,actualPlatform:data.actualPlatform,
                       imageId:data.imageId,reference:plan.reference] + data.inputs
            if (transport == 'offline') {
                String n = "ingot-${plan.service}.tar"
                check(data.tar == n, '服务 TAR 缺失')
                row.file = 'images/' + n
                copy(image.directory.resolve(n),dir.resolve(row.file))
                row.sha256 = sha(dir.resolve(row.file))
                check(row.sha256 == data.tarSha256, '归集期间镜像 TAR 变化')
            } else {
                check(data.pushStatus == 'verified' && data.repoDigest, '所选服务尚未全部推送并回读')
                row.repoDigest = data.repoDigest
                captureReference(dir,row,"references/${plan.service}.json",image.docker)
            }
            return row
        }
        Map plan = plan()
        Map batch = read(output.resolve(".work/${env}/${plan.buildId}/plan.json"))
        Map manifest = [schema:1,kind:'standard',version:plan.rootVersion,environment:env,profile:env,
                        buildId:plan.buildId,scope:scope(services),auditMode:options.auditMode,platformId:platformId(rows, plan.platform),transport:transport,
                        mode:transport.toUpperCase(Locale.ROOT),commit:plan.commit,dirty:plan.dirty,createdAt:batch.createdAt,
                        services:rows,tools:tools.collectInto(dir,transport),compatibility:compatibility,
                        environmentMaterial:[state:'external',source:'target'],phase:'P5',deploymentReady:true,
                        components:ReleaseMaterials.externalComponents(repo),
                        externalDependencies:['Linux、Bash、sha256sum、Docker 和 Compose v2','对应平台、磁盘和网络',
                            '客户配置、证书、外置数据库及中间件健康检查','经核对的升级来源或初装基线']]
        put(dir,'tools.tsv',bootstrap(manifest.tools))
        put(dir,'release.tsv',env + '\texternal\t' + manifest.scope + '\n')
        put(dir,'README.md',guide(manifest,dir))
        Map result = publish(dir,manifest,output)
        bases[transport] = [root:dir,manifest:manifest,sha256:result.sha256]
        announce(result)
    }

    void deliver() {
        check(ready && choices, '客户包尚未完成预检')
        Map base = reused ?: bases[choices.mode == 'ONLINE' ? 'online' : 'offline']
        check(base != null, '缺少已核验标准包')
        Path dir = Files.createDirectory(temp.resolve('delivery'))
        copyTree(base.root,dir,['manifest.json','SHA256SUMS','README.md'])
        copyTree(temp.resolve('extras'),dir)
        ['manifest.json','SHA256SUMS','README.md'].each { n ->
            copy(base.root.resolve(n),dir.resolve('provenance/application-' + n))
        }
        if (exporter) {
            exporter.outputWriter().withCloseable { it.write(base.sha256 + '\n') }
            check(exporter.waitFor() == 0, '加密未完成')
            Path cipher = temp.resolve('environment.tar.age')
            check(Files.size(cipher) > 0, '加密结果为空')
            copy(cipher,dir.resolve(protection.file))
            protection.sha256 = sha(cipher)
        }
        Map manifest = new LinkedHashMap(base.manifest)
        manifest.remove('files')
        manifest.putAll([kind:'delivery', mode:choices.mode, customer:choices.customer, batch:choices.batch,
                         applicationSha256:base.sha256, applicationManifestSha256:sha(base.root.resolve('manifest.json')),
                         components:components, environmentMaterial:protection ?: base.manifest.environmentMaterial])
        if (Files.exists(dir.resolve('release.tsv'))) {
            Files.delete(dir.resolve('release.tsv'))
            put(dir,'release.tsv',env + '\t' + (protection?.mode ?: 'external') + '\t' + manifest.scope + '\n')
        }
        put(dir,'README.md',guide(manifest,dir))
        announce(publish(dir,manifest,output))
    }

    private void announce(Map result) {
        root.logger.lifecycle("制品 ${result.archive}\nSHA-256 ${result.sha256}\n请独立交接摘要，并按包内 README 核对外置配置、组件和目标机条件。")
    }
}
