package top.sywyar.pixivdownload.config.credential;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** 当前 macOS 用户的登录钥匙串。文件型钥匙串接口不要求应用签名授权，未签名的发行包也能使用。 */
final class MacKeychain implements SystemSecretStore {
    private static final byte[] SERVICE = "PixivDownloader credential key".getBytes(StandardCharsets.UTF_8);
    private static final int NOT_FOUND = -25300;
    private static final int UNLOCKED_AND_WRITABLE = 1 | 4;
    private static final int MAX_SECRET_BYTES = 64;

    private static final class Native {
        private static final Linker LINKER = Linker.nativeLinker();
        // 系统框架只存在于 dyld 共享缓存，必须按名称打开，不能先解析为真实文件。
        private static final SymbolLookup LIBRARY = SymbolLookup.libraryLookup(
                "/System/Library/Frameworks/Security.framework/Security", Arena.global());
        private static final MethodHandle STATUS = LINKER.downcallHandle(LIBRARY.findOrThrow("SecKeychainGetStatus"),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        private static final MethodHandle ADD = LINKER.downcallHandle(LIBRARY.findOrThrow("SecKeychainAddGenericPassword"),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
        private static final MethodHandle FIND = LINKER.downcallHandle(LIBRARY.findOrThrow("SecKeychainFindGenericPassword"),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        private static final MethodHandle FREE = LINKER.downcallHandle(LIBRARY.findOrThrow("SecKeychainItemFreeContent"),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
    }

    @Override
    public String unavailableReason() {
        try {
            return call(arena -> {
                MemorySegment state = arena.allocate(JAVA_INT);
                int status = (int) Native.STATUS.invokeWithArguments(MemorySegment.NULL, state);
                if (status != 0) return "the login keychain is unavailable (status " + status + ")";
                return (state.get(JAVA_INT, 0) & UNLOCKED_AND_WRITABLE) == UNLOCKED_AND_WRITABLE
                        ? null : "the login keychain is locked";
            });
        } catch (IOException failure) {
            return failure.getMessage();
        }
    }

    @Override
    public byte[] find(String id) throws IOException {
        return call(arena -> {
            byte[] account = id.getBytes(StandardCharsets.US_ASCII);
            MemorySegment length = arena.allocate(JAVA_INT);
            MemorySegment content = arena.allocate(ADDRESS);
            int status = (int) Native.FIND.invokeWithArguments(MemorySegment.NULL,
                    SERVICE.length, arena.allocateFrom(JAVA_BYTE, SERVICE), account.length, arena.allocateFrom(JAVA_BYTE, account),
                    length, content, MemorySegment.NULL);
            if (status == NOT_FOUND) return null;
            if (status != 0) throw new IOException("the login keychain refused access (status " + status + ")");
            MemorySegment data = content.get(ADDRESS, 0);
            int size = length.get(JAVA_INT, 0);
            try {
                if (size <= 0 || size > MAX_SECRET_BYTES) throw new IOException("the login keychain returned an invalid key");
                data = data.reinterpret(size);
                return data.toArray(JAVA_BYTE);
            } finally {
                if (data.byteSize() > 0) data.fill((byte) 0);
                Native.FREE.invokeWithArguments(MemorySegment.NULL, data);
            }
        });
    }

    @Override
    public void save(String id, byte[] secret) throws IOException {
        call(arena -> {
            byte[] account = id.getBytes(StandardCharsets.US_ASCII);
            MemorySegment content = arena.allocateFrom(JAVA_BYTE, secret);
            try {
                int status = (int) Native.ADD.invokeWithArguments(MemorySegment.NULL,
                        SERVICE.length, arena.allocateFrom(JAVA_BYTE, SERVICE), account.length, arena.allocateFrom(JAVA_BYTE, account),
                        secret.length, content, MemorySegment.NULL);
                if (status != 0) throw new IOException("the login keychain did not store the key (status " + status + ")");
                return null;
            } finally { content.fill((byte) 0); }
        });
    }

    @FunctionalInterface
    private interface Operation<T> { T run(Arena arena) throws Throwable; }

    private static <T> T call(Operation<T> operation) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            return operation.run(arena);
        } catch (IOException failure) {
            throw failure;
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            throw new IOException("the login keychain is unavailable", failure);
        }
    }
}
