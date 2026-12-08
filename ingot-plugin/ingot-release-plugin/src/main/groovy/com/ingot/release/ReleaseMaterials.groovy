package com.ingot.release

import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.nio.file.*
import static com.ingot.release.ReleaseArchive.*

/** 明确归集公共材料与可选组件；运行凭据由独立的受控快照进程处理。 */
class ReleaseMaterials {
    static final List SERVICES = ['auth','bff','gateway','iam','member','security']
    static final List PROXY = ['nginx-domains.conf','nginx-ip.conf','application.locations.conf','application.security.conf','README.md']
    static final Map MIGRATIONS = [auth:['auth/migrations/001_security_ledger.sql','auth/migrations/002_security_ledger_retention_indexes.sql'],
                                    iam:['iam/migrations/039_security_mutation_result.sql']]
    static final List COMPONENTS = ['platform','tenant','mysql','redis','minio','nacos','xxl-job']
    static Map externalComponents() {
        def versions = [mysql:'8.0.44', redis:'8.2.0', minio:'核对实例 API 及对象数据版本',
                        nacos:'3.x OpenAPI', 'xxl-job':'3.3.2']
        def endpoints = [mysql:'可连通的四库地址及授权账号', redis:'认证地址及持久化策略',
                         minio:'S3 API、bucket 和持久卷', nacos:'地址、namespace、Group 及读取权限',
                         'xxl-job':'调度中心地址及执行器网络']
        COMPONENTS.collectEntries { name ->
            [(name):[state:'external', requirement:versions[name] ?: '与后端及另一端版本兼容',
                      prerequisite:endpoints[name] ?: '目标端 dist、同源代理、域名和证书',
                      action:'首次安装前由目标方核验；更新默认保留已装版本']]
        }
    }
    final ReleaseJob job
    ReleaseMaterials(ReleaseJob job) { this.job = job }

    static Map yaml(Path path) {
        new Yaml(new SafeConstructor(new LoaderOptions())).load(Files.readString(path)) as Map
    }

    private static List references(String template) {
        (template =~ /\$\{([A-Z][A-Z0-9_]*)(?=[:}])/).collect { it[1] }
    }

    Map standard(Path dir, List<String> services) {
        boolean full = services == SERVICES
        def repo = job.repo
        def deploy = repo.resolve('deploy/services')
        ['README.md','SAME-ORIGIN-LOGIN.md','services-env/README.md','preflight.py','runtime_env.py',
         'standalone-deploy.sh','swarm-deploy.sh','ingot-net.sh','ingot-overlay.sh'].each { f ->
            copy(deploy.resolve(f),dir.resolve('services/' + f))
        }
        ['4c8g','8c16g','16c32g'].each { size ->
            def f = "env-templates/env.${size}.template"
            copy(deploy.resolve(f),dir.resolve('services/' + f))
        }
        services.each { s -> copy(deploy.resolve("run-${s}.sh"),dir.resolve("services/run-${s}.sh")) }
        ['docker-compose.yml','docker-compose.standalone.yml'].each { f ->
            if (full) copy(deploy.resolve(f),dir.resolve('services/' + f))
            else {
                Map model = yaml(deploy.resolve(f))
                model.services = model.services.findAll { k,v -> k in services.collect { 'ingot-' + it } }
                check(model.services.size() == services.size(), '编排缺少所选服务')
                model.services.values().each { svc ->
                    if (svc.depends_on instanceof List) svc.depends_on.retainAll(model.services.keySet())
                    if (svc.depends_on instanceof Map) svc.depends_on.keySet().retainAll(model.services.keySet())
                    if (!svc.depends_on) svc.remove('depends_on')
                }
                // JSON 同时是合法的 Compose YAML，避免输出语言专属类型标签。
                put(dir,'services/' + f,json(model))
            }
        }
        copy(repo.resolve('deploy/release/deploy.sh'),dir.resolve('deploy.sh'))
        ['host-operations.sh','maintenance-host.sh','installed.sh','deploy.env.example'].each { f ->
            copy(repo.resolve('deploy/release/' + f),dir.resolve('services/' + f))
        }
        String group = job.env.toUpperCase(Locale.ROOT) + '_GROUP'
        def imports = services.collectEntries { s ->
            Path profile = job.options.session.modules[s].projectDir.toPath().resolve("src/main/resources/application-${job.env}.yml")
            def names = yaml(profile).spring.config.import.collect {
                check(it.startsWith('optional:nacos:'), '无法识别的 Nacos 导入')
                it.substring('optional:nacos:'.length()).replace('${spring.application.name}', 'in-service-' + s)
            }
            names.each { n -> check(n ==~ /in-[a-z-]+\.yml/ && Files.isRegularFile(repo.resolve("nacos/${group}/${n}")), 'Nacos Data ID 不完整') }
            [(s):names]
        }
        // Bootstrap fields are needed before any Data ID can be fetched.
        def bootstrapKeys = new TreeSet<String>()
        def variables = services.collectEntries { service ->
            def profile = job.options.session.modules[service].projectDir.toPath().resolve("src/main/resources/application-${job.env}.yml")
            bootstrapKeys.addAll(references(Files.readString(profile)))
            def keys = imports[service].collectMany { n -> references(Files.readString(repo.resolve("nacos/${group}/${n}"))) }.toSet()
            [(service):keys]
        }
        put(dir,'services/runtime-templates/common.env.template',bootstrapKeys.collect { it + '=\n' }.join(''))
        variables.each { service, keys ->
            put(dir,"services/runtime-templates/${service}.env.template",(keys - bootstrapKeys).sort().collect { it + '=\n' }.join(''))
        }
        put(dir,'nacos/requirements.json',json([group:group, imports:imports, source:'target-or-protected']))
        def requirements = [:]
        services.each { s ->
            List scripts = MIGRATIONS.getOrDefault(s, [])
            scripts.each { f -> copy(repo.resolve('databases/' + f), dir.resolve('databases/migrations/' + f)) }
            requirements[s] = [sourceVersions:[], status:scripts ? 'requires-database-history' : 'no-declared-migration',
                    migrations:scripts.collect { 'databases/migrations/' + it }, config:imports[s],
                    dependency:'preserve-unselected-services', upgrade:'requires-verified-source-baseline']
        }
        copy(repo.resolve('deploy/release/database/history.sql'),dir.resolve('databases/history.sql'))
        services.findAll { it in ['auth','iam','member','security'] }.each { service ->
            def contract = repo.resolve("deploy/release/database/${service}.json")
            def snapshot = read(contract)
            if (full) snapshot.sources.each { path, digest ->
                check(sha(repo.resolve(path)) == digest, "权威 SQL 已变化，需重新生成并核验结构指纹 ${service}")
            }
            MIGRATIONS.getOrDefault(service,[]).each { path ->
                check(snapshot.migrations[Path.of(path).fileName.toString()]?.sha256 == sha(repo.resolve('databases/'+path)), '迁移与结构核验不匹配')
            }
            copy(contract,dir.resolve("databases/contracts/${service}.json"))
        }
        if (full) {
            Map iam = read(repo.resolve('databases/iam/manifest.json'))
            def sequence = []
            (iam.schemas + iam.frameworkSchemas + [iam.bootstrap]).eachWithIndex { f, i ->
                relative(f)
                check(f.endsWith('.sql') && f != iam.initialAccounts, 'IAM 初装来源无效')
                String n = 'databases/init/iam/' + String.format('%02d-',i+1) + Path.of(f).fileName
                copy(repo.resolve(f), dir.resolve(n))
                sequence << n
            }
            Map init = [iam:sequence]
            ['auth','member','security'].each { s ->
                String sql = Files.readString(repo.resolve("databases/ingot_${s}.sql"))
                // 从宿主库导出中仅投影 DDL 和下方显式纳管的正式种子。
                def ddl = (sql =~ /(?ims)^CREATE TABLE (?:IF NOT EXISTS )?(?:`[a-z0-9_]+`|[a-z0-9_]+)\s*\([^;]*?^\) ENGINE=[^;]+;/).collect { it }
                int expected = (sql =~ /(?im)^CREATE TABLE /).count
                check(expected > 0 && ddl.size() == expected, "无法完整提取 ${s} 结构")
                String n = "databases/init/${s}/schema.sql"
                put(dir,n,"SET time_zone = '+00:00';\n" + ddl.join('\n\n') + '\n')
                init[s] = [n]
                def allowed = s == 'member' ? ['member_role'] : s == 'security' ? [
                    'credential_policy_config','gateway_endpoint_group','gateway_rate_limit_rule','gateway_violation_escalation',
                    'login_failure_protection_policy','security_challenge_policy','session_concurrency_policy','account_lockout_policy_config'] : []
                if (allowed) {
                    def seeds = sql.readLines().findAll { line -> allowed.any { line.startsWith("INSERT INTO `${it}` (") } }
                    check(allowed.every { name -> seeds.any { it.startsWith("INSERT INTO `${name}` (") } } &&
                            seeds.every { it.endsWith(';') }, "正式种子缺失 ${s}")
                    put(dir,"databases/init/${s}/seeds.sql",seeds.join('\n')+'\n')
                    init[s] << "databases/init/${s}/seeds.sql".toString()
                }
            }
            String account = Files.readString(repo.resolve(iam.initialAccounts))
            def password = ~/'\{bcrypt\}\$2[aby]\$[0-9]{2}\$[.\/a-zA-Z0-9]{53}'/
            check((account =~ password).count == 1, '初始账号模板与权威来源不符')
            put(dir,'databases/init/iam/initial-account.sql',account.replaceFirst(password,'@ingot_platform_hash'))
            init.iam << 'databases/init/iam/initial-account.sql'
            String clients = Files.readString(repo.resolve('databases/bff_client_init.sql'))
            clients = clients.replaceAll(/(?m)^USE ingot_auth;$/, '')
            ['platform','tenant'].each { side ->
                clients = clients.replace("'in-bff-${side}'", "@ingot_${side}_client")
                String old = "'http://localhost:5400/bff/auth/${side}/callback,https://bff.ingotcloud.top/bff/auth/${side}/callback'"
                check(clients.contains(old), 'OAuth 回调权威来源已变化')
                clients = clients.replace(old, "@ingot_${side}_redirect").replaceFirst("'system'", "@ingot_${side}_scope")
            }
            put(dir,'databases/init/auth/bff-clients.sql',clients)
            init.auth << 'databases/init/auth/bff-clients.sql'
            put(dir,'databases/init/sequence.json',json([databases:init, initialAccount:'per-instance-private-input',
                      sources:['databases/iam/manifest.json','databases/framework-tables.json'], deploymentReady:true]))
        }
        put(dir, 'docs/operations.md', '''# 交付包操作说明

1. 先从独立渠道取得整包 SHA-256，校验原归档后解包。保留原归档备查。
2. 按[目标机手册](./target.md)准备实例配置。解包后先运行 `./deploy.sh prepare-tools`，再执行 `check`。离线包从镜像 TAR 载入，在线包按仓库摘要拉取。
3. 用全量包执行首次 `install`，已有实例用新包执行 `upgrade`。按实际返回的计划和[维护手册](./maintenance.md)完成待办。

目标机需 Linux、Bash、GNU 基础工具、Docker 和 Compose v2。首次平台账号由目标机私有输入生成。更新以当前已验收的实例版本、数据库迁移位点和配置为基线。用安装根的 `deploy.sh status` 查状态，退出码 3 表示待外部核验，4 表示待业务验收，0 表示完成。
''')
        put(dir,'docs/target.md',Files.readString(repo.resolve('deploy/release/TARGET.md')).replace('./MAINTENANCE.md','./maintenance.md'))
        copy(repo.resolve('deploy/release/MAINTENANCE.md'),dir.resolve('docs/maintenance.md'))
        String ledger = Files.readString(repo.resolve('databases/auth/README.md'))
        ledger = ledger.replaceAll(/\[([^\]]+)\]\(([^)]+)\)/) { match, label, reference ->
            String sql = reference.startsWith('migrations/') ? "auth/${reference}" :
                    reference.startsWith('../iam/migrations/') ? reference.substring(3) : null
            if (sql && Files.isRegularFile(dir.resolve('databases/migrations/' + sql)))
                return "[${label}](../databases/migrations/${sql})"
            return "${label}（见同版本源码）"
        }
        put(dir,'docs/ledger.md',ledger)
        scan(dir)
        return requirements
    }

    void scan(Path folder) {
        files(folder).each { n ->
            check(!n.tokenize('/').any { it in ['.git','.idea','.gradle','node_modules'] || it.endsWith('.log') }, '载荷包含私有状态')
            job.options.session.scanPublic(folder.resolve(n),n)
        }
    }

    Map supplements(Path dir, Map choices, List platforms, String transport) {
        Map components = externalComponents()
        ['platform','tenant'].each { end ->
            Path dist = choices[end + 'Dist']
            if (!dist) return
            check(Files.isRegularFile(dist.resolve('index.html')), "${end} dist 缺少 index.html")
            String version = choices[end + 'Version'] ?: read(dist.resolveSibling('package.json')).version
            segment(version)
            files(dist).findAll { !(it.tokenize('/').last() in ['.DS_Store','Thumbs.db','desktop.ini']) }.each { n -> copy(dist.resolve(n), dir.resolve("frontend/${end}/${n}")) }
            def frontendFiles = inventory(dir.resolve("frontend/${end}"), files(dir.resolve("frontend/${end}")))
            components[end] = [distSha256:sha(json(frontendFiles).getBytes('UTF-8')),state:'included', version:version, entry:"frontend/${end}/index.html",
                               compatibility:'verify-other-frontend-and-backend-before-update']
        }
        if (choices.platformDist || choices.tenantDist) PROXY.each { n -> copy(choices.proxyDir.resolve(n),dir.resolve('frontend/proxy/' + n)) }
        choices.middleware.each { component ->
            Path source = (choices.middlewareDir ?: job.output.resolve('components')).resolve(component)
            Path metadata = job.temp.resolve("${component}-component.json")
            copy(source.resolve('component.json'), metadata)
            job.options.session.scanPublic(metadata,'component.json')
            Map kit = read(metadata)
            check(kit.name == component && kit.version && kit.source && kit.files instanceof Map && !kit.files.empty &&
                    kit.compose && kit.files.containsKey(kit.compose) && kit.persistence && kit.dependencies instanceof List, "中间件 ${component} 材料不完整")
            segment(kit.version)
            check(kit.source instanceof String && kit.source ==~ /[A-Za-z0-9][A-Za-z0-9._@:\/-]*/ &&
                    !kit.source.contains('://') && !kit.source.contains('..') && kit.images instanceof List &&
                    kit.images*.platform.unique(false).size() == kit.images.size(), '组件来源或镜像清单无效')
            Map recorded = [state:'included', version:kit.version, source:kit.source, persistence:kit.persistence,
                            dependencies:kit.dependencies, compose:"middleware/${component}/${kit.compose}", images:[]]
            kit.files.each { n, hash ->
                relative(n)
                check(!(n.toLowerCase(Locale.ROOT) ==~ /.*\.(tar|tgz|gz|br|zip|jar|7z)/), '中间件镜像须使用专用清单')
                def to = dir.resolve("middleware/${component}/${n}")
                copy(source.resolve(n), to)
                check(sha(to) == hash, '中间件配置摘要不符')
            }
            def compose = yaml(dir.resolve(recorded.compose))
            def svc = kit.service ?: component
            check(compose.services instanceof Map && compose.services.keySet() == [svc].toSet(), '单个组件编排须只包含所声明服务')
            platforms.each { platform ->
                def r = kit.images.find { it.platform == platform }
                check(r && r.imageId ==~ /sha256:[0-9a-f]{64}/ && r.reference instanceof String, "中间件缺少 ${platform} 身份")
                check(r.reference ==~ /[a-z0-9.\/:_-]+:[A-Za-z0-9_.-]+/ && !r.reference.endsWith(':latest') &&
                        compose.services[svc].image in [r.reference, r.repoDigest, '${INGOT_COMPONENT_IMAGE}'] &&
                        compose.services[svc].image, '中间件编排与固定镜像不符')
                def image = r.subMap(['reference','platform','imageId'])
                if (transport == 'offline') {
                    relative(r.tar)
                    image.file = "middleware/${component}/images/${platform.tokenize('/').last()}.tar".toString()
                    Path tar = dir.resolve(image.file)
                    copy(source.resolve(r.tar),tar)
                    check(sha(tar) == r.sha256, '中间件 TAR 摘要不符')
                    job.options.session.verifyRecorded(tar, image)
                    image.sha256 = r.sha256
                } else {
                    check(r.repoDigest ==~ /[a-z0-9.\/:_-]+@sha256:[0-9a-f]{64}/, '在线中间件缺少固定引用')
                    // 组件供方提供可扫描的同一镜像，验证后只交付精确仓库引用。
                    relative(r.tar)
                    Path tar = job.temp.resolve("${component}-${platform.tokenize('/').last()}.tar")
                    copy(source.resolve(r.tar),tar)
                    check(sha(tar) == r.sha256, '中间件扫描来源不符')
                    job.options.session.verifyRecorded(tar, image)
                    Files.delete(tar)
                    relative(r.manifest)
                    image.repoDigest = r.repoDigest
                    image.manifest = "middleware/${component}/references/${platform.tokenize('/').last()}.json".toString()
                    Path manifest = dir.resolve(image.manifest)
                    copy(source.resolve(r.manifest),manifest)
                    check(r.repoDigest.startsWith(r.reference.substring(0,r.reference.lastIndexOf(':')) + '@sha256:') &&
                            sha(manifest) == r.repoDigest.tokenize(':').last() && read(manifest).config?.digest == r.imageId,
                            '在线中间件仓库摘要、manifest 和镜像 ID 不符')
                }
                recorded.images << image
            }
            components[component] = recorded
        }
        // 大型镜像已按 Docker 层、config 和 ID 逐项核验。
        def scannedImages = components.values().collectMany { c -> (c.images ?: []).collect { it.file }.findAll() }.toSet()
        files(dir).findAll { !(it in scannedImages) }.each { job.options.session.scanPublic(dir.resolve(it), it) }
        if (choices.platformDist || choices.tenantDist) components.proxy = [state:'included', templates:PROXY,
                sha256:sha(json(inventory(dir.resolve('frontend/proxy'), PROXY)).getBytes('UTF-8')),
                prerequisites:['目标域名或 IP 双端口','TLS 证书及私钥由目标机提供','两端 /login/ 和 /api 同源路由']]
        return components
    }
}
