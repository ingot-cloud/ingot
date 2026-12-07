package com.ingot.env;

import com.sun.jna.platform.win32.*;

import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.*;
import org.junit.jupiter.api.io.TempDir;

import static com.ingot.env.PrivateFiles.OS;
import static org.junit.jupiter.api.Assertions.*;

/**
 * <p>在真实 NTFS 上验证私有 ACL、目录联接拒绝和文件占用时的原值保护。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@EnabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
class WindowsFilesTest {
    @TempDir
    Path temp;

    @Test
    void unexpectedReaderIsRejected() throws Exception {
        Path dir = temp.toRealPath().resolve("private");
        OS.directory(dir);
        Path input = dir.resolve("fixture");
        OS.atomic(input, "sample", false);
        OS.verify(input);
        var view = Files.getFileAttributeView(input, AclFileAttributeView.class);
        String users = Advapi32Util.getAccountBySid("S-1-5-32-545").fqn;
        var principal = input.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(users);
        var original = view.getAcl();
        var expanded = new ArrayList<>(original);
        expanded.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(principal)
                .setPermissions(AclEntryPermission.READ_ATTRIBUTES).build());
        try {
            view.setAcl(expanded);
            assertThrows(Formats.Problem.class, () -> OS.read(input));
        } finally {
            view.setAcl(original);
        }
    }

    @Test
    void junctionIsRejected() throws Exception {
        Path dir = temp.toRealPath();
        Files.createDirectory(dir.resolve("target"));
        Process p = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", "junction", "target")
                .directory(dir.toFile()).start();
        assertEquals(0, p.waitFor());
        try {
            assertThrows(Formats.Problem.class, () -> OS.safe(dir.resolve("junction/file")));
        } finally {
            Files.delete(dir.resolve("junction"));
        }
    }

    @Test
    void sharingViolationLeavesOriginalIntact() throws Exception {
        Path dir = temp.toRealPath().resolve("private");
        OS.directory(dir);
        Path input = dir.resolve("fixture");
        OS.atomic(input, "original", false);
        var handle = Kernel32.INSTANCE.CreateFile(input.toString(), WinNT.GENERIC_READ, WinNT.FILE_SHARE_READ,
                null, WinNT.OPEN_EXISTING, WinNT.FILE_ATTRIBUTE_NORMAL, null);
        assertNotEquals(WinBase.INVALID_HANDLE_VALUE, handle);
        try {
            assertThrows(java.io.IOException.class, () -> OS.atomic(input, "new", true));
        } finally {
            Kernel32.INSTANCE.CloseHandle(handle);
        }
        assertEquals("original", OS.read(input));
    }
}
