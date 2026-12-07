package com.ingot.env;

import com.sun.jna.*;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;

import static com.ingot.env.Formats.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * <p>托管目录只允许当前用户访问。写入先落盘，再在同一目录安装。</p>
 *
 * @author jy
 * @since 1.0.0
 */
abstract class PrivateFiles {
    static final PrivateFiles OS = Platform.isWindows() ? new WindowsFiles() : new UnixFiles();

    abstract Closeable lock(Path dir, boolean readonly) throws IOException;

    abstract void verify(Path path) throws IOException;

    abstract void create(Path path, boolean directory) throws IOException;

    abstract void ordinary(Path path) throws IOException;

    abstract int links(Path path) throws IOException;

    abstract void sync(Path dir) throws IOException;

    abstract void install(Path stage, Path path, boolean replace) throws IOException;

    void safe(Path path) throws IOException {
        for (Path p = path; p != null; p = p.getParent()) {
            if (Files.notExists(p, NOFOLLOW_LINKS)) continue;
            require(!Files.isSymbolicLink(p), "拒绝链接 " + p);
            ordinary(p);
        }
    }

    void directory(Path path) throws IOException {
        safe(path);
        if (Files.exists(path)) return;
        directory(path.getParent());
        try {
            create(path, true);
        } catch (FileAlreadyExistsException ignored) {
            safe(path);
        }
        verify(path);
        sync(path.getParent());
    }

    String read(Path path) throws IOException {
        safe(path);
        if (Files.notExists(path)) return null;
        verify(path);
        require(Files.isRegularFile(path, NOFOLLOW_LINKS) && links(path) == 1, "需要独立普通文件 " + path);
        return file(path);
    }

    void write(Path path, String text, boolean replace, Path stage) throws IOException {
        directory(path.getParent());
        verify(path.getParent());
        installText(path, text, replace, stage);
    }

    // env.gradle 位于公开脚本旁。仅通过私有暂存目录独占创建，不修改仓库目录权限。
    void createConfig(Path path, String text, Path privateDir) throws IOException {
        verify(privateDir);
        installText(path, text, false, privateDir.resolve(".ingot-" + UUID.randomUUID()));
        sync(privateDir);
    }

    private void installText(Path path, String text, boolean replace, Path stage) throws IOException {
        safe(path);
        if (Files.exists(path, NOFOLLOW_LINKS)) read(path);
        create(stage, false);
        try {
            verify(stage);
            try (var channel = FileChannel.open(stage, StandardOpenOption.WRITE, NOFOLLOW_LINKS)) {
                var bytes = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
            install(stage, path, replace);
            sync(path.getParent());
        } finally {
            Files.deleteIfExists(stage);
        }
    }

    void atomic(Path path, String text, boolean replace) throws IOException {
        write(path, text, replace, path.resolveSibling(".ingot-" + UUID.randomUUID()));
    }

    void recover(Path path, Path stage, String expected) throws IOException {
        safe(stage);
        safe(path);
        if (Files.notExists(stage)) return;
        verify(stage);
        int count = links(stage);
        require(count == 1 || count == 2 && Files.exists(path) && Files.isSameFile(path, stage), "暂存文件链接异常");
        byte[] part = Files.readAllBytes(stage), full = expected.getBytes(StandardCharsets.UTF_8);
        require(part.length <= full.length && Arrays.equals(part, 0, part.length, full, 0, part.length), "暂存文件与恢复记录不符");
        Files.delete(stage);
    }
}
