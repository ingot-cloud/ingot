package com.ingot.plugin.assemble

import com.ingot.plugin.assemble.extension.AssembleExtension
import org.gradle.api.Project
import static com.ingot.plugin.assemble.ImageFiles.require

/** 将已登记服务的模块镜像任务与按范围调用的根入口接到同一次构建。 */
class ServiceImages {
    static final List ENVIRONMENTS = ['dev', 'test', 'prod'].asImmutable()
    static final Map STEPS = [shiftDockerfile:'stage', dockerBuild:'build', dockerSave:'save',
                              dockerVerify:'verify', dockerPush:'push'].asImmutable()

    static void register(Project project, AssembleExtension extension) {
        def extras = project.rootProject.extensions.extraProperties
        if (!extras.has('ingotImageSession')) {
            def build = new ImageSession(project.rootProject)
            extras.set('ingotImageSession', build)
            project.gradle.projectsEvaluated { build.registerRootTasks() }
            project.gradle.taskGraph.whenReady { graph -> build.prepare(graph) }
        }
        ImageSession session = extras.get('ingotImageSession')
        String service = extension.serviceName
        require(service ==~ /[a-z][a-z0-9-]*/, 'serviceName 无效')
        require(!session.modules.containsKey(service), "重复服务 ${service}")
        session.modules[service] = project
        ENVIRONMENTS.each { env ->
            String suffix = env.capitalize()
            STEPS.each { prefix, step ->
                String dependency = [stage:'ingotAssemble', build:"shiftDockerfile${suffix}", save:"dockerBuild${suffix}",
                                     verify:"dockerBuild${suffix}", push:"dockerVerify${suffix}"][step]
                def task = project.tasks.register(prefix + suffix) {
                    // 模块下只把推送放进常用分组，其余步骤由推送和交付带上。
                    if (step == 'push') group = 'ingot'
                    description = step == 'push' ? "构建并推送 ${service} 的 ${suffix} 镜像" : "${service} / ${env} / ${step}"
                    dependsOn project.tasks.named(dependency)
                    usesService(session.locks)
                    notCompatibleWithConfigurationCache('镜像批次使用实际任务图、来源及本机文件锁')
                    doLast { session.execute(service, env, step) }
                }
                session.operations[project.path + ':' + task.name] = [service: service, env: env, step: step]
            }
        }
    }
}
