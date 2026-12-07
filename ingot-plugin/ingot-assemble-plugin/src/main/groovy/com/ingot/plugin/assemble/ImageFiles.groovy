package com.ingot.plugin.assemble

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.GradleException
import org.gradle.process.ExecOperations
import javax.inject.Inject

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest

/** 构建记录、内容摘要与外部工具的脱敏执行。 */
class ImageFiles {
    private final ExecOperations processes

    @Inject
    ImageFiles(ExecOperations processes) {
        this.processes = processes
    }

    static void require(boolean ok, String message) {
        if (!ok) throw new GradleException(message)
    }

    static String sha(Path path) {
        def digest = MessageDigest.getInstance('SHA-256')
        Files.newInputStream(path).withCloseable {
            new DigestInputStream(it, digest).transferTo(OutputStream.nullOutputStream())
        }
        return digest.digest().encodeHex().toString()
    }

    static Map read(Path path) {
        require(Files.isRegularFile(path), "缺少构建记录 ${path.fileName}")
        def value = new JsonSlurper().parse(path.toFile(), 'UTF-8')
        require(value instanceof Map, '构建记录格式错误')
        return value as Map
    }

    static void write(Path path, Map record) {
        def tmp = Files.createTempFile(path.parent, '.record-', '.tmp')
        try {
            Files.writeString(tmp, JsonOutput.prettyPrint(JsonOutput.toJson(record)) + '\n')
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    Map run(File cwd, List args, byte[] stdin = null) {
        def stdout = new ByteArrayOutputStream()
        def stderr = new ByteArrayOutputStream()
        def result = processes.exec {
            workingDir cwd
            commandLine args.collect { it.toString() }
            environment 'LC_ALL', 'C'
            if (stdin != null) standardInput = new ByteArrayInputStream(stdin)
            standardOutput = stdout
            errorOutput = stderr
            ignoreExitValue = true
        }
        return [code:result.exitValue, out:stdout.toString('UTF-8').trim(), err:stderr.toString('UTF-8').trim()]
    }

    /** 保留仓库原始 manifest 字节，以便准备机离线核对 repoDigest 与 config ID。 */
    void captureManifest(File cwd, String docker, String pinned, Path target) {
        def executor = processes
        Files.createDirectories(target.parent)
        Files.newOutputStream(target, java.nio.file.StandardOpenOption.CREATE_NEW).withCloseable { output ->
            def result = executor.exec {
                workingDir cwd
                commandLine docker, 'buildx', 'imagetools', 'inspect', '--raw', pinned
                standardOutput = output
                errorOutput = OutputStream.nullOutputStream()
                ignoreExitValue = true
            }
            require(result.exitValue == 0, '无法读取固定仓库引用')
        }
    }

    String checked(File cwd, List args, String step) {
        def result = run(cwd, args)
        require(result.code == 0, "${step} 失败（退出码 ${result.code}）")
        return result.out
    }
}
