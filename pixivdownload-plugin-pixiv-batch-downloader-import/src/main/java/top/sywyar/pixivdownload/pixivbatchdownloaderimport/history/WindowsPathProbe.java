package top.sywyar.pixivdownload.pixivbatchdownloaderimport.history;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.file.FileSystems;
import java.nio.file.Path;

import static java.lang.foreign.ValueLayout.*;

/** Windows 缺失文件探测。不得用末段 NOFOLLOW 查询代替，它仍会穿过祖先链接。 */
final class WindowsPathProbe {
    private static final int OBJ_CASE_INSENSITIVE = 0x40, OBJ_DONT_REPARSE = 0x1000;
    private static final int STATUS_OBJECT_NAME_NOT_FOUND = 0xc0000034, STATUS_OBJECT_PATH_NOT_FOUND = 0xc000003a;
    private static final MethodHandle QUERY = queryHandle();

    private static MethodHandle queryHandle() {
        if (java.io.File.separatorChar != '\\' || ADDRESS.byteSize() != 8) return null;
        try {
            // ntdll.dll 在 Windows 进程启动时已装入。固定模块名，不接受外部目录。
            var symbol = SymbolLookup.libraryLookup("ntdll.dll", Arena.ofAuto()).find("NtQueryFullAttributesFile");
            if (symbol.isEmpty()) return null;
            var descriptor = FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS);
            return Linker.nativeLinker().downcallHandle(symbol.get(), descriptor);
        } catch (IllegalArgumentException | IllegalCallerException | UnsupportedOperationException | LinkageError unavailable) {
            return null;
        }
    }

    static boolean definitelyMissing(Path file) {
        if (QUERY == null || file.getFileSystem() != FileSystems.getDefault()) return false;
        // UNC、Win32 尾点别名和超出 UNICODE_STRING 的路径交回 JDK 逐级核验。
        String path = file.toString();
        if (!file.isAbsolute() || path.startsWith("\\") || path.endsWith(".") || path.contains(".\\")
                || path.length() + 4 > 0xffff / Character.BYTES) return false;
        try (Arena arena = Arena.ofConfined()) {
            var text = arena.allocateFrom(JAVA_CHAR, ("\\??\\" + path).toCharArray());
            var name = arena.allocate(16, 8); // UNICODE_STRING
            name.set(JAVA_SHORT, 0, (short) text.byteSize());
            name.set(JAVA_SHORT, 2, (short) text.byteSize());
            name.set(ADDRESS, 8, text);
            var attributes = arena.allocate(48, 8); // OBJECT_ATTRIBUTES
            attributes.set(JAVA_INT, 0, (int) attributes.byteSize());
            attributes.set(ADDRESS, 16, name);
            attributes.set(JAVA_INT, 24, OBJ_CASE_INSENSITIVE | OBJ_DONT_REPARSE);
            var result = arena.allocate(56, 8); // FILE_NETWORK_OPEN_INFORMATION
            int status = (int) QUERY.invokeWithArguments(attributes, result);
            return status == STATUS_OBJECT_NAME_NOT_FOUND || status == STATUS_OBJECT_PATH_NOT_FOUND;
        } catch (Throwable failure) {
            if (failure instanceof Error fatal) throw fatal;
            return false;
        }
    }
}
