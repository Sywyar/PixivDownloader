package top.sywyar.pixivdownload.config.credential;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.plugin.api.database.migration.MigrationFiles;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;

/**
 * 安装主密钥只在受保护后落盘。部署方提供的密钥优先；否则 Windows 使用 DPAPI，macOS 使用登录钥匙串，
 * Linux 桌面使用 Secret Service。系统存储不可用时（服务器、容器）使用仅当前用户可读的密钥文件。
 * 方式在首次生成时选定并随密钥保存，之后不自动切换。
 */
final class CredentialKeyProtection {
    static final String KEY_FILE_PROPERTY = "pixivdownload.credential-key-file";
    static final String KEY_FILE_ENV = "PIXIVDOWNLOAD_CREDENTIAL_KEY_FILE";
    /** 值为 file 时，新安装不写入系统存储；Windows 与已生成的密钥不受影响。 */
    static final String PROTECTION_PROPERTY = "pixivdownload.credential-protection";
    static final int MAX_WRAPPED_BYTES = 64 * 1024;
    static final byte WINDOWS = 1;
    static final byte EXTERNAL = 2;
    static final byte KEYCHAIN = 3;
    static final byte SECRET_SERVICE = 4;
    static final byte LOCAL_FILE = 5;
    private static final Logger LOG = LoggerFactory.getLogger(CredentialKeyProtection.class);
    private static final byte[] MAGIC = "PDCRED01".getBytes(StandardCharsets.US_ASCII);
    private static final int NONCE_BYTES = 12;
    private static final int ID_BYTES = 16;
    private static volatile String reportedFailure;
    /** 只保留当前安装的一个密钥：运行中钥匙串被锁定时插件仍可读取凭据，macOS 也不会反复请求授权。 */
    private static volatile SystemKey unlocked;

    private record SystemKey(String entry, byte[] key) {}

    private CredentialKeyProtection() {}

    /** 选择新安装的保护方式；读取已有密钥时以文件记录的方式为准。 */
    static byte mode() {
        if (externalKeyPath() != null) return EXTERNAL;
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.startsWith("windows")) return WINDOWS;
        byte system = os.startsWith("mac") ? KEYCHAIN : SECRET_SERVICE;
        String reason = "file".equals(System.getProperty(PROTECTION_PROPERTY)) ? "requested by configuration"
                : systemStore(system).unavailableReason();
        byte mode = reason == null ? system : LOCAL_FILE;
        LOG.info("Credential key protection selected: mode={}, systemStoreSkipped={}", name(mode), reason == null ? "no" : reason);
        return mode;
    }

    static byte[] protect(byte[] payload, byte mode) throws IOException {
        byte[] wrapped = switch (mode) {
            case WINDOWS -> WindowsCredentialProtection.apply(payload, true);
            case EXTERNAL, LOCAL_FILE -> seal(mode, fileKey(mode, true), new byte[0], payload);
            case KEYCHAIN, SECRET_SERVICE -> {
                byte[] id = installationId(payload);
                yield seal(mode, systemKey(mode, id, true), id, payload);
            }
            default -> throw new IOException("Unsupported credential key protection");
        };
        try {
            if (wrapped.length > MAX_WRAPPED_BYTES - MAGIC.length - 1) throw new IOException("Protected credential key is too large");
            return ByteBuffer.allocate(MAGIC.length + 1 + wrapped.length).put(MAGIC).put(mode).put(wrapped).array();
        } finally { Arrays.fill(wrapped, (byte) 0); }
    }

    static byte storedMode(byte[] content) throws IOException {
        if (content.length <= MAGIC.length || content.length > MAX_WRAPPED_BYTES
                || !Arrays.equals(MAGIC, Arrays.copyOf(content, MAGIC.length)))
            throw new IOException("Invalid protected credential key file");
        byte mode = content[MAGIC.length];
        if (mode < WINDOWS || mode > LOCAL_FILE) throw new IOException("Unsupported credential key protection");
        return mode;
    }

    static byte[] unprotect(byte[] content) throws IOException {
        byte mode = storedMode(content);
        byte[] wrapped = Arrays.copyOfRange(content, MAGIC.length + 1, content.length);
        try {
            byte[] payload = switch (mode) {
                case WINDOWS -> WindowsCredentialProtection.apply(wrapped, false);
                case EXTERNAL, LOCAL_FILE -> open(mode, fileKey(mode, false), 0, wrapped);
                default -> {
                    if (wrapped.length < ID_BYTES) throw new IOException("Invalid protected credential key size");
                    yield open(mode, systemKey(mode, Arrays.copyOf(wrapped, ID_BYTES), false), ID_BYTES, wrapped);
                }
            };
            reportedFailure = null;
            return payload;
        } catch (IOException failure) {
            // 调用方按插件隔离失败且不展示原因；同一原因只记录一次，避免每次读取凭据都重复输出。
            String summary = name(mode) + ": " + failure.getMessage();
            if (!summary.equals(reportedFailure)) {
                reportedFailure = summary;
                LOG.error("Plugin credentials cannot be unlocked: mode={}, reason={}", name(mode), failure.getMessage());
            }
            throw failure;
        } finally { Arrays.fill(wrapped, (byte) 0); }
    }

    private static String name(byte mode) {
        return switch (mode) {
            case WINDOWS -> "windows-dpapi";
            case EXTERNAL -> "external-key-file";
            case KEYCHAIN -> "macos-keychain";
            case SECRET_SERVICE -> "linux-secret-service";
            default -> "local-key-file";
        };
    }

    private static SystemSecretStore systemStore(byte mode) {
        return mode == KEYCHAIN ? new MacKeychain() : new LinuxSecretService();
    }

    /** 由随机主密钥单向派生，重写同一安装密钥时复用原条目，不向系统存储留下多余记录。 */
    private static byte[] installationId(byte[] payload) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update("pixivdownload-credential-key-id".getBytes(StandardCharsets.US_ASCII));
            digest.update(payload, 1, payload.length - 1);
            return Arrays.copyOf(digest.digest(), ID_BYTES);
        } catch (GeneralSecurityException failure) {
            throw new IOException("Credential key identity is unavailable", failure);
        }
    }

    private static byte[] systemKey(byte mode, byte[] id, boolean create) throws IOException {
        String entry = HexFormat.of().formatHex(id);
        SystemKey held = unlocked;
        if (held != null && held.entry().equals(entry)) return held.key().clone();
        SystemSecretStore store = systemStore(mode);
        byte[] key = store.find(entry);
        // 锁定的密钥环可能把条目报告为不存在；先区分原因，也避免写入时弹出解锁对话框。
        String unavailable = key == null ? store.unavailableReason() : null;
        if (unavailable != null) throw new IOException(unavailable);
        if (key == null && create) {
            byte[] created = new byte[32];
            new SecureRandom().nextBytes(created);
            try { store.save(entry, created); }
            finally { Arrays.fill(created, (byte) 0); }
            key = store.find(entry);
        }
        if (key == null) throw new IOException("the protection key for this installation is not in the system key store of the current user");
        if (key.length == 32) {
            unlocked = new SystemKey(entry, key.clone());
            return key;
        }
        Arrays.fill(key, (byte) 0);
        throw new IOException("the system key store returned an invalid key");
    }

    private static byte[] fileKey(byte mode, boolean create) throws IOException {
        if (mode == EXTERNAL) return readExternalKey();
        Path path = RuntimeFiles.pluginCredentialLocalSecretPath();
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (!create) throw new IOException("the local protection key file is missing; restore " + path.getFileName());
            byte[] created = new byte[32];
            new SecureRandom().nextBytes(created);
            byte[] encoded = Base64.getEncoder().encode(created);
            try { InstallationCredentialKeys.publish(path, encoded); }
            finally {
                Arrays.fill(created, (byte) 0);
                Arrays.fill(encoded, (byte) 0);
            }
        }
        return readKeyFile(path);
    }

    private static byte[] seal(byte mode, byte[] key, byte[] id, byte[] payload) throws IOException {
        byte[] nonce = new byte[NONCE_BYTES];
        new SecureRandom().nextBytes(nonce);
        byte[] result = cipher(Cipher.ENCRYPT_MODE, mode, key, id, nonce, payload, 0);
        try { return ByteBuffer.allocate(id.length + NONCE_BYTES + result.length).put(id).put(nonce).put(result).array(); }
        finally { Arrays.fill(result, (byte) 0); }
    }

    private static byte[] open(byte mode, byte[] key, int idBytes, byte[] wrapped) throws IOException {
        int offset = idBytes + NONCE_BYTES;
        if (wrapped.length < offset + 16) {
            Arrays.fill(key, (byte) 0);
            throw new IOException("Invalid protected credential key size");
        }
        return cipher(Cipher.DECRYPT_MODE, mode, key, Arrays.copyOf(wrapped, idBytes),
                Arrays.copyOfRange(wrapped, idBytes, offset), wrapped, offset);
    }

    private static byte[] cipher(int operation, byte mode, byte[] key, byte[] id, byte[] nonce,
                                 byte[] input, int offset) throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(operation, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(MAGIC);
            cipher.updateAAD(new byte[]{mode});
            cipher.updateAAD(id);
            return cipher.doFinal(input, offset, input.length - offset);
        } catch (GeneralSecurityException failure) {
            throw new IOException("Credential key protection could not be unlocked with the configured secret", failure);
        } finally { Arrays.fill(key, (byte) 0); }
    }

    private static String externalKeyPath() {
        String configured = System.getProperty(KEY_FILE_PROPERTY);
        if (configured == null) configured = System.getenv(KEY_FILE_ENV);
        return configured == null || configured.isBlank() ? null : configured;
    }

    private static byte[] readExternalKey() throws IOException {
        String configured = externalKeyPath();
        if (configured == null) throw new IOException("Credential protection requires PIXIVDOWNLOAD_CREDENTIAL_KEY_FILE");
        Path path;
        try { path = Path.of(configured); }
        catch (RuntimeException invalid) { throw new IOException("Invalid credential protection secret path"); }
        return readKeyFile(path);
    }

    private static byte[] readKeyFile(Path path) throws IOException {
        MigrationFiles.requirePlain(path, false);
        byte[] bytes;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) { bytes = input.readNBytes(65); }
        try {
            if (bytes.length > 64) throw new IOException("Invalid credential protection secret length");
            String encoded = new String(bytes, StandardCharsets.US_ASCII).strip();
            byte[] key;
            try { key = Base64.getDecoder().decode(encoded); }
            catch (IllegalArgumentException invalid) { throw new IOException("Invalid credential protection secret encoding"); }
            if (key.length == 32 && Base64.getEncoder().encodeToString(key).equals(encoded)) return key;
            Arrays.fill(key, (byte) 0);
            throw new IOException("Credential protection secret must contain exactly 32 bytes in canonical Base64");
        } finally { Arrays.fill(bytes, (byte) 0); }
    }
}
