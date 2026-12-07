package com.ingot.plugin.assemble.task

import com.ingot.plugin.assemble.utils.Utils
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** 将 Gradle 实际生成的归档装配为服务 JAR。 */
class AssembleTask extends DefaultTask {
    @Internal String outputDirPath

    /** 镜像任务在各自隔离的上下文中直接装配归档。 */
    @Internal boolean useArchiveInPlace

    private def producer() {
        def boot = project.tasks.findByName('bootJar')
        return boot?.enabled ? boot : project.tasks.findByName('jar')
    }

    AssembleTask() {
        group = 'ingot'
        description = '装配当前模块的 JAR'
    }

    @Internal
    File getStagedJar() {
        if (useArchiveInPlace) return producer().archiveFile.get().asFile
        def output = Utils.getOutputDirPathOrDefault(project, outputDirPath)
        return new File(Utils.projectOutputPath(output, project), project.name + '.jar')
    }

    @TaskAction
    void assembleRelease() {
        def producer = producer()
        File source = producer?.archiveFile?.get()?.asFile
        if (!producer?.enabled || !source?.isFile() || !source.length() || !producer.state.executed ||
                producer.state.skipMessage in ['SKIPPED', 'NO-SOURCE']) {
            throw new GradleException("缺少当前模块的 JAR: ${project.path}")
        }
        if (useArchiveInPlace) {
            if (producer.archiveVersion.orNull != project.version.toString()) {
                throw new GradleException("JAR 归档版本与服务版本不符: ${project.path}")
            }
            return
        }
        def target = stagedJar.toPath()
        Files.createDirectories(target.parent)
        def temp = Files.createTempFile(target.parent, '.assemble-', '.tmp')
        try {
            Files.copy(source.toPath(), temp, StandardCopyOption.REPLACE_EXISTING)
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
