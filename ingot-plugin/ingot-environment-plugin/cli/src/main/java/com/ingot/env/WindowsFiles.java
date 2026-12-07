package com.ingot.env;

import com.sun.jna.*;
import com.sun.jna.platform.win32.*;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;

import java.io.*;
import java.nio.file.*;
import java.util.*;

import static com.ingot.env.Formats.*;
import static com.sun.jna.platform.win32.WinNT.*;

/**
 * <p>Windows 本地 NTFS 存储。创建时指定受保护的 DACL，替换时要求写入完成。</p>
 *
 * @author jy
 * @since 1.0.0
 */
final class WindowsFiles extends PrivateFiles {
    /**
     * <p>将当前用户专属的 SDDL 转为创建文件所需的安全描述符。</p>
     *
     * @author jy
     * @since 1.0.0
     */
    private interface Sddl extends StdCallLibrary {
        boolean ConvertStringSecurityDescriptorToSecurityDescriptorW(WString text, int revision,
                                                                     PointerByReference result, Pointer length);
    }

    private static final Kernel32 K = Kernel32.INSTANCE;
    private static final Sddl SDDL = Native.load("Advapi32", Sddl.class);
    private static final int REVISION = 1, ABANDONED = 0x80, WRITE_THROUGH = 8, REPLACE = 1;
    private static final String SYSTEM = "S-1-5-18", ADMINS = "S-1-5-32-544";
    private final String sid = currentSid();

    private static String currentSid() {
        var token = new HANDLEByReference();
        require(Advapi32.INSTANCE.OpenProcessToken(K.GetCurrentProcess(), TOKEN_QUERY, token), "无法识别 Windows 用户");
        try {
            return Advapi32Util.getTokenAccount(token.getValue()).sidString;
        } finally {
            K.CloseHandle(token.getValue());
        }
    }

    private static IOException failure(Path path) {
        return new FileSystemException(path.toString(), null, "Windows " + K.GetLastError());
    }

    @Override
    Closeable lock(Path dir, boolean readonly) throws IOException {
        String name = "Global\\IngotEnv-" + hash(dir.toRealPath().toString().toLowerCase(Locale.ROOT));
        HANDLE mutex = K.CreateMutex(null, false, name);
        if (mutex == null) throw failure(dir);
        int status = K.WaitForSingleObject(mutex, 0);
        if (status != 0 && status != ABANDONED) {
            K.CloseHandle(mutex);
            throw new Problem("另一次操作进行中或无法锁定目录 " + dir);
        }
        return () -> {
            K.ReleaseMutex(mutex);
            K.CloseHandle(mutex);
        };
    }

    @Override
    void ordinary(Path path) throws IOException {
        int attrs = K.GetFileAttributes(path.toString());
        if (attrs == WinBase.INVALID_FILE_ATTRIBUTES) throw failure(path);
        require((attrs & FILE_ATTRIBUTE_REPARSE_POINT) == 0, "拒绝 Windows 重解析点 " + path);
    }

    @Override
    void verify(Path path) throws IOException {
        require(!path.toString().startsWith("\\\\") && K.GetDriveType(path.getRoot().toString()) == WinBase.DRIVE_FIXED
                && "NTFS".equalsIgnoreCase(Files.getFileStore(path).type()), "请使用本地 NTFS 目录 " + path);
        var security = Advapi32Util.getFileSecurityDescriptor(path.toFile(), false);
        String message = "请核对 NTFS 所有者和权限，仅向本人、SYSTEM 或 Administrators 授权 " + path;
        require(sid.equals(Advapi32Util.convertSidToStringSid(security.getOwner())) && security.getDiscretionaryACL() != null, message);
        boolean owner = false;
        for (var entry : security.getDiscretionaryACL().getACEs()) {
            if (entry instanceof ACCESS_DENIED_ACE) continue;
            require(entry instanceof ACCESS_ALLOWED_ACE, message);
            String account = ((ACCESS_ALLOWED_ACE) entry).getSidString();
            require(account.equals(sid) || SYSTEM.equals(account) || ADMINS.equals(account), message);
            owner |= account.equals(sid);
        }
        require(owner, message);
    }

    @Override
    void create(Path path, boolean directory) throws IOException {
        String descriptor = "O:" + sid + "D:P(A;" + (directory ? "OICI" : "") + ";FA;;;" + sid + ")";
        var ptr = new PointerByReference();
        if (!SDDL.ConvertStringSecurityDescriptorToSecurityDescriptorW(new WString(descriptor), REVISION, ptr, null))
            throw failure(path);
        try {
            var attrs = new WinBase.SECURITY_ATTRIBUTES();
            attrs.lpSecurityDescriptor = ptr.getValue();
            if (directory) {
                if (!K.CreateDirectory(path.toString(), attrs)) throw failure(path);
            } else {
                HANDLE handle = K.CreateFile(path.toString(), GENERIC_WRITE, 0, attrs, CREATE_NEW, FILE_ATTRIBUTE_NORMAL, null);
                if (WinBase.INVALID_HANDLE_VALUE.equals(handle)) throw failure(path);
                K.CloseHandle(handle);
            }
        } finally {
            K.LocalFree(ptr.getValue());
        }
    }

    @Override
    int links(Path path) throws IOException {
        HANDLE handle = K.CreateFile(path.toString(), FILE_READ_ATTRIBUTES, FILE_SHARE_READ, null, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, null);
        if (WinBase.INVALID_HANDLE_VALUE.equals(handle)) throw failure(path);
        try {
            var info = new WinBase.FILE_STANDARD_INFO();
            if (!K.GetFileInformationByHandleEx(handle, WinBase.FileStandardInfo, info.getPointer(),
                    new WinDef.DWORD(info.size()))) throw failure(path);
            info.read();
            return info.NumberOfLinks;
        } finally {
            K.CloseHandle(handle);
        }
    }

    @Override
    void install(Path stage, Path path, boolean replace) throws IOException {
        if (!K.MoveFileEx(stage.toString(), path.toString(), new WinDef.DWORD(WRITE_THROUGH | (replace ? REPLACE : 0))))
            throw failure(path);
    }

    @Override
    void sync(Path dir) { /* 同目录安装已使用 MOVEFILE_WRITE_THROUGH。 */ }
}
