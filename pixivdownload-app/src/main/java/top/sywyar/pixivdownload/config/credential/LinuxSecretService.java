package top.sywyar.pixivdownload.config.credential;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** 通过 libsecret 使用桌面会话的 Secret Service（GNOME Keyring、KWallet 等），不触发解锁对话框。 */
final class LinuxSecretService implements SystemSecretStore {
    private static final String SCHEMA = "io.github.sywyar.PixivDownloader.CredentialKey";
    private static final String ATTRIBUTE = "installation";
    private static final int LOAD_SECRETS = 1 << 3;
    private static final int MAX_SECRET_CHARS = 128;

    private static final class Native {
        private static final Linker LINKER = Linker.nativeLinker();
        // 依赖库的符号经同一句柄解析，无需分别加载 GLib 与 GObject。
        private static final SymbolLookup LIBRARY = SymbolLookup.libraryLookup("libsecret-1.so.0", Arena.global());
        private static final MemorySegment STRING_HASH = LIBRARY.findOrThrow("g_str_hash");
        private static final MemorySegment STRING_EQUAL = LIBRARY.findOrThrow("g_str_equal");
        private static final MethodHandle TABLE_NEW = function("g_hash_table_new", ADDRESS, ADDRESS, ADDRESS);
        private static final MethodHandle TABLE_INSERT = function("g_hash_table_insert", JAVA_INT, ADDRESS, ADDRESS, ADDRESS);
        private static final MethodHandle TABLE_UNREF = action("g_hash_table_unref", ADDRESS);
        private static final MethodHandle OBJECT_UNREF = action("g_object_unref", ADDRESS);
        private static final MethodHandle LIST_FREE = action("g_list_free", ADDRESS);
        private static final MethodHandle ERROR_FREE = action("g_error_free", ADDRESS);
        private static final MethodHandle SCHEMA_NEW = function("secret_schema_newv", ADDRESS, ADDRESS, JAVA_INT, ADDRESS);
        private static final MethodHandle SCHEMA_UNREF = action("secret_schema_unref", ADDRESS);
        private static final MethodHandle SERVICE = function("secret_service_get_sync", ADDRESS, JAVA_INT, ADDRESS, ADDRESS);
        private static final MethodHandle COLLECTION = function("secret_collection_for_alias_sync",
                ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS);
        private static final MethodHandle COLLECTION_LOCKED = function("secret_collection_get_locked", JAVA_INT, ADDRESS);
        private static final MethodHandle SEARCH = function("secret_service_search_sync",
                ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS);
        private static final MethodHandle ITEM_LOCKED = function("secret_item_get_locked", JAVA_INT, ADDRESS);
        private static final MethodHandle ITEM_SECRET = function("secret_item_get_secret", ADDRESS, ADDRESS);
        private static final MethodHandle VALUE_TEXT = function("secret_value_get_text", ADDRESS, ADDRESS);
        private static final MethodHandle VALUE_UNREF = action("secret_value_unref", ADDRESS);
        private static final MethodHandle STORE = function("secret_password_storev_sync",
                JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS);

        private static MethodHandle function(String name, MemoryLayout result, MemoryLayout... arguments) {
            return LINKER.downcallHandle(LIBRARY.findOrThrow(name), FunctionDescriptor.of(result, arguments));
        }

        private static MethodHandle action(String name, MemoryLayout... arguments) {
            return LINKER.downcallHandle(LIBRARY.findOrThrow(name), FunctionDescriptor.ofVoid(arguments));
        }
    }

    /** 没有会话总线时 GLib 会尝试启动一个，须在加载原生库前排除服务器与容器。 */
    private static void requireSession() throws IOException {
        String runtime = System.getenv("XDG_RUNTIME_DIR");
        String address = System.getenv("DBUS_SESSION_BUS_ADDRESS");
        if ((address == null || address.isBlank())
                && (runtime == null || runtime.isBlank() || !Files.exists(Path.of(runtime, "bus"))))
            throw new IOException("the system keyring needs the desktop session of the current user");
    }

    @Override
    public String unavailableReason() {
        try {
            requireSession();
            return call(arena -> {
                MemorySegment service = service(arena);
                MemorySegment collection = MemorySegment.NULL;
                try {
                    MemorySegment error = arena.allocate(ADDRESS);
                    collection = (MemorySegment) Native.COLLECTION.invokeWithArguments(
                            service, arena.allocateFrom("default"), 0, MemorySegment.NULL, error);
                    check(error);
                    if (isNull(collection)) return "the desktop session has no default keyring";
                    return (int) Native.COLLECTION_LOCKED.invokeWithArguments(collection) != 0 ? "the default system keyring is locked" : null;
                } finally {
                    unref(collection);
                    unref(service);
                }
            });
        } catch (IOException failure) {
            return failure.getMessage();
        }
    }

    @Override
    public byte[] find(String id) throws IOException {
        requireSession();
        return call(arena -> {
            MemorySegment schema = schema(arena);
            MemorySegment attributes = attributes(arena, id);
            MemorySegment service = MemorySegment.NULL;
            MemorySegment items = MemorySegment.NULL;
            try {
                service = service(arena);
                MemorySegment error = arena.allocate(ADDRESS);
                // 不带 UNLOCK 标志：锁定的条目照常返回，由下方明确报错。
                items = (MemorySegment) Native.SEARCH.invokeWithArguments(
                        service, schema, attributes, LOAD_SECRETS, MemorySegment.NULL, error);
                check(error);
                if (isNull(items)) return null;
                MemorySegment item = items.reinterpret(ADDRESS.byteSize()).get(ADDRESS, 0);
                try {
                    if ((int) Native.ITEM_LOCKED.invokeWithArguments(item) != 0)
                        throw new IOException("the default system keyring is locked");
                    return secret(item);
                } finally { unref(item); }
            } finally {
                if (!isNull(items)) Native.LIST_FREE.invokeWithArguments(items);
                unref(service);
                Native.TABLE_UNREF.invokeWithArguments(attributes);
                Native.SCHEMA_UNREF.invokeWithArguments(schema);
            }
        });
    }

    @Override
    public void save(String id, byte[] secret) throws IOException {
        call(arena -> {
            MemorySegment schema = schema(arena);
            MemorySegment attributes = attributes(arena, id);
            byte[] encoded = Base64.getEncoder().encode(secret);
            MemorySegment text = arena.allocate(encoded.length + 1L);
            try {
                MemorySegment.copy(encoded, 0, text, JAVA_BYTE, 0, encoded.length);
                MemorySegment error = arena.allocate(ADDRESS);
                int stored = (int) Native.STORE.invokeWithArguments(schema, attributes, arena.allocateFrom("default"),
                        arena.allocateFrom("PixivDownloader credential key"), text, MemorySegment.NULL, error);
                check(error);
                if (stored == 0) throw new IOException("the system keyring did not store the key");
                return null;
            } finally {
                text.fill((byte) 0);
                Arrays.fill(encoded, (byte) 0);
                Native.TABLE_UNREF.invokeWithArguments(attributes);
                Native.SCHEMA_UNREF.invokeWithArguments(schema);
            }
        });
    }

    private static byte[] secret(MemorySegment item) throws Throwable {
        MemorySegment value = (MemorySegment) Native.ITEM_SECRET.invokeWithArguments(item);
        if (isNull(value)) throw new IOException("the system keyring did not return the key");
        try {
            MemorySegment text = (MemorySegment) Native.VALUE_TEXT.invokeWithArguments(value);
            if (isNull(text)) throw new IOException("the system keyring returned an invalid key");
            byte[] encoded = text.reinterpret(MAX_SECRET_CHARS).getString(0, StandardCharsets.US_ASCII)
                    .getBytes(StandardCharsets.US_ASCII);
            try { return Base64.getDecoder().decode(encoded); }
            finally { Arrays.fill(encoded, (byte) 0); }
        } catch (IllegalArgumentException | IndexOutOfBoundsException invalid) {
            throw new IOException("the system keyring returned an invalid key");
        } finally { Native.VALUE_UNREF.invokeWithArguments(value); }
    }

    private static MemorySegment service(Arena arena) throws Throwable {
        MemorySegment error = arena.allocate(ADDRESS);
        var service = (MemorySegment) Native.SERVICE.invokeWithArguments(0, MemorySegment.NULL, error);
        check(error);
        if (isNull(service)) throw new IOException("the system keyring is unavailable");
        return service;
    }

    private static MemorySegment schema(Arena arena) throws Throwable {
        MemorySegment types = table();
        try {
            // 值为 SECRET_SCHEMA_ATTRIBUTE_STRING（0）。
            Native.TABLE_INSERT.invokeWithArguments(types, arena.allocateFrom(ATTRIBUTE), MemorySegment.NULL);
            return (MemorySegment) Native.SCHEMA_NEW.invokeWithArguments(arena.allocateFrom(SCHEMA), 0, types);
        } finally { Native.TABLE_UNREF.invokeWithArguments(types); }
    }

    private static MemorySegment attributes(Arena arena, String id) throws Throwable {
        MemorySegment values = table();
        Native.TABLE_INSERT.invokeWithArguments(values, arena.allocateFrom(ATTRIBUTE), arena.allocateFrom(id));
        return values;
    }

    private static MemorySegment table() throws Throwable {
        return (MemorySegment) Native.TABLE_NEW.invokeWithArguments(Native.STRING_HASH, Native.STRING_EQUAL);
    }

    private static void unref(MemorySegment object) throws Throwable {
        if (!isNull(object)) Native.OBJECT_UNREF.invokeWithArguments(object);
    }

    private static boolean isNull(MemorySegment address) { return address.equals(MemorySegment.NULL); }

    /** GError 布局为 domain、code 与消息指针；消息来自会话总线，不含密钥。 */
    private static void check(MemorySegment holder) throws Throwable {
        MemorySegment error = holder.get(ADDRESS, 0);
        if (isNull(error)) return;
        try {
            int code = error.reinterpret(8).get(JAVA_INT, 4);
            throw new IOException("the system keyring is unavailable (error " + code + ")");
        } finally { Native.ERROR_FREE.invokeWithArguments(error); }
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
            // 缺少 libsecret 时类初始化失败。
            throw new IOException("the system keyring library is unavailable", failure);
        }
    }
}
