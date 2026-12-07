package com.ingot.env;

import com.sun.jna.*;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.*;

import static com.ingot.env.Formats.*;

/**
 * <p>Unix 与旧工具共用目录 flock，保留私有权限及目录同步。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class UnixFiles extends PrivateFiles {
    /**
     * <p>目录描述符和进程所有者的 POSIX 接口。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    private interface LibC extends Library {
        int open(String path, int flags);

        int flock(int fd, int flags);

        int close(int fd);

        int geteuid();
    }

    private static final LibC C = Native.load(Platform.C_LIBRARY_NAME, LibC.class);
    private static final int SHARED = 1, EXCLUSIVE = 2, NONBLOCKING = 4;

    @Override
    Closeable lock(Path dir, boolean readonly) {
        int fd = C.open(dir.toString(), 0);
        require(fd >= 0, "无法打开待锁定目录 " + dir);
        if (C.flock(fd, (readonly ? SHARED : EXCLUSIVE) | NONBLOCKING) != 0) {
            C.close(fd);
            throw new Problem("另一次操作进行中，请稍后重试 " + dir);
        }
        return () -> C.close(fd);
    }

    @Override
    void verify(Path path) throws IOException {
        var attrs = Files.readAttributes(path, "unix:uid,mode", LinkOption.NOFOLLOW_LINKS);
        require((int) attrs.get("uid") == C.geteuid() && ((int) attrs.get("mode") & 0077) == 0,
                "请核对所有者和权限 " + path + "（目录 700，文件 600）");
    }

    @Override
    void create(Path path, boolean directory) throws IOException {
        var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
        if (directory) Files.createDirectory(path, mode);
        else Files.createFile(path, mode);
    }

    @Override
    void ordinary(Path path) { /* 公共入口已核对符号链接。 */ }

    @Override
    int links(Path path) throws IOException {
        return (int) Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
    }

    @Override
    void sync(Path dir) throws IOException {
        try (var channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    @Override
    void install(Path stage, Path path, boolean replace) throws IOException {
        if (replace) Files.move(stage, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        else {
            Files.createLink(path, stage);
            Files.delete(stage);
        }
    }
}
