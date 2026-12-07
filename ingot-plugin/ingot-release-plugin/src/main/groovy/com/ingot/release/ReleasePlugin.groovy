package com.ingot.release

import org.gradle.api.*
import org.gradle.api.services.*
import java.nio.file.*
import static com.ingot.release.ReleaseArchive.*

/** 注册 TEST、PROD 标准包和客户交付入口，并在任何镜像操作前运行交付输入检查。 */
class ReleasePlugin implements Plugin<Project> {
    void apply(Project root) {
        check(root == root.rootProject, 'Release 插件须应用在根工程')
        def resources = root.gradle.sharedServices.registerIfAbsent('ingotReleaseWork', ReleaseWork) { maxParallelUsages.set(1) }
        root.gradle.projectsEvaluated {
            def session = root.ext.ingotImageSession
            Map jobs = [:]
            ([(''):root] + session.modules).each { service, project ->
                ['test','prod'].each { env ->
                    def job = new ReleaseJob(root, project, service ?: null, env)
                    jobs[job] = register(job, resources, session)
                }
            }
            def guard = { job, graph ->
                def tasks = jobs[job]
                ['Package','Publish','Deliver'].findAll { graph.hasTask(tasks[it].get()) }
            }
            root.gradle.taskGraph.whenReady { graph ->
                jobs.each { job, tasks ->
                    job.actions = guard(job, graph)
                    if (!job.actions) return
                    check(graph.hasTask(tasks.prepare.get()), '发布任务不可跳过输入检查')
                    if ('Deliver' in job.actions) {
                        check(graph.hasTask(tasks.deliveryInputs.get()), '客户交付不能跳过输入准备')
                        def mode = job.options.delivery().mode
                        check(mode == 'REUSE' || graph.hasTask(tasks[mode == 'OFFLINE' ? 'Package' : 'Publish'].get()), '缺少标准包依赖')
                        if (mode == 'REUSE') check(!graph.allTasks.any {session.operations.containsKey(it.path)}, 'REUSE 不可与镜像构建或推送混合执行')
                    }
                    ['Package':'Save','Publish':'Push'].each { action, step ->
                        if (action in job.actions) check(job.options.scope(false).every { s ->
                            graph.hasTask(session.modules[s].path + ":docker${step}${job.suffix}")
                        }, '标准包所选镜像依赖不完整')
                    }
                }
            }
            session.modules.values().each { module ->
                module.tasks.matching { it.name in ['jar','bootJar','ingotAssemble'] }.configureEach {
                    mustRunAfter(jobs.values()*.prepare)
                }
            }
            session.operations.each { path, op ->
                def module = session.modules[op.service]
                module.tasks.named(path.tokenize(':').last()).configure {
                    mustRunAfter(jobs.values()*.prepare)
                    doFirst {
                        jobs.keySet().findAll { it.actions }.each { check(it.ready, '发布输入尚未通过，停止镜像操作') }
                    }
                }
            }
        }
    }

    private static Map register(ReleaseJob job, def resources, def session) {
        def tasks = [:]
        def register = { String action, Closure configure ->
            job.project.tasks.register("ingot${action}${job.service?.capitalize() ?: ''}${job.suffix}") {
                group = 'ingot'
                description = "${action} ${job.env} ${job.service ?: '所选服务'}"
                usesService(resources)
                usesService(session.locks)
                notCompatibleWithConfigurationCache('发布依赖和受控快照按本次调用解析')
                configure.delegate = delegate
                configure.resolveStrategy = Closure.DELEGATE_FIRST
                configure()
            }
        }
        tasks.deliveryInputs = register('PrepareDeliveryInputs') {
            dependsOn {
                // Check 工具由同次检出构建；不执行环境 Setup。
                job.options.option('ingotIncludeEnvironment','delivery.includeEnvironment',false).toString() == 'true' ?
                        job.root.gradle.includedBuild('ingot-environment-plugin').task(':cli:installDist') : []
            }
        }
        tasks.prepare = register('PrepareRelease') {
            mustRunAfter tasks.deliveryInputs
            doLast { job.prepare(resources.get()) }
        }
        ['Package':'Save','Publish':'Push'].each { action, step ->
            tasks[action] = register(action) {
                dependsOn tasks.prepare
                dependsOn { job.options.scope(false).collect { session.modules[it].tasks.named("docker${step}${job.suffix}") } }
                doLast { job.standard(action == 'Package' ? 'offline' : 'online') }
            }
        }
        tasks.Deliver = register('Deliver') {
            dependsOn tasks.prepare, tasks.deliveryInputs
            dependsOn {
                switch (job.options.delivery().mode) {
                    case 'OFFLINE': return tasks.Package
                    case 'ONLINE': return tasks.Publish
                    default: return []
                }
            }
            doLast { job.deliver() }
        }
        return tasks
    }
}

/** 关闭配置加密进程并回收本次调用的独立暂存目录。 */
abstract class ReleaseWork implements BuildService<BuildServiceParameters.None>, AutoCloseable {
    private final List<Path> dirs = []
    private final List<Process> children = []

    synchronized Path temp() {
        Path dir = Files.createTempDirectory('ingot-release-').toRealPath()
        dirs.add(dir)
        return dir
    }
    synchronized void track(Process child) { children.add(child) }
    void close() {
        children.each { child ->
            if (child.alive) {
                try { child.outputStream.close() } catch (IOException ignored) {}
                child.descendants().forEach { it.destroyForcibly() }
                child.destroyForcibly()
                child.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        dirs.each { dir -> check(dir.toFile().deleteDir(), '无法回收本次发布的暂存目录') }
    }
}
