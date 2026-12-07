package com.ingot.plugin.assemble

import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** 从依赖执行前持锁至本次 Gradle 构建结束，异常时也释放。 */
abstract class ImageLocks implements BuildService<BuildServiceParameters.None>, AutoCloseable {
    private final Map<Path, FileChannel> channels = [:]

    synchronized void lock(Path file) {
        if (channels.containsKey(file)) return
        Files.createDirectories(file.parent)
        def channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        try {
            ImageFiles.require(channel.tryLock() != null, '另一个镜像构建正在使用相同的检出或输出批次')
            channels[file] = channel
        } catch (Exception e) {
            channel.close()
            throw e
        }
    }

    @Override
    synchronized void close() {
        channels.values().toList().reverseEach { it.close() }
        channels.clear()
    }
}
