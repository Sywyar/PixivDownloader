package top.sywyar.pixivdownload.config.credential;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;

/**
 * 真实钥匙串或 Secret Service 的往返检查。它会在当前用户的系统存储中写入一个条目，因此不是普通测试，
 * 只由系统平台工作流在一次性会话中运行：先以 write 启动，再以 read 启动，确认另一进程无需交互即可解锁。
 */
public final class SystemKeyStoreCheck {
    private SystemKeyStoreCheck() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Expected write|read and a working directory");
        boolean mac = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("mac");
        SystemSecretStore store = mac ? new MacKeychain() : new LinuxSecretService();
        byte mode = mac ? CredentialKeyProtection.KEYCHAIN : CredentialKeyProtection.SECRET_SERVICE;
        Path file = Path.of(args[1]).resolve("protected.key");
        byte[] payload = new byte[33];
        for (int i = 1; i < payload.length; i++) payload[i] = (byte) i;
        if (args[0].equals("write")) {
            require(CredentialKeyProtection.mode() == mode, "the system key store was not selected: " + store.unavailableReason());
            byte[] pending = CredentialKeyProtection.protect(payload, mode);
            payload[0] = 1;
            byte[] completed = CredentialKeyProtection.protect(payload, mode);
            require(Arrays.equals(pending, 0, 25, completed, 0, 25), "rewriting one installation key changed its store entry");
            Files.write(file, completed);
        } else {
            payload[0] = 1;
            byte[] key = Files.readAllBytes(file);
            byte[] unknown = key.clone();
            unknown[9] ^= 1;
            rejects(unknown);
            require(Arrays.equals(CredentialKeyProtection.unprotect(key), payload), "another process read a different key");
            byte[] damaged = key.clone();
            damaged[damaged.length - 1] ^= 1;
            rejects(damaged);
            require(store.find(HexFormat.of().formatHex(key, 9, 25)).length == 32, "the store entry has an unexpected size");
            require(store.find("0".repeat(32)) == null, "a missing entry was reported as present");
        }
        System.out.println("PASS: system key store " + args[0]);
    }

    private static void rejects(byte[] content) {
        try {
            CredentialKeyProtection.unprotect(content);
        } catch (IOException expected) {
            return;
        }
        throw new IllegalStateException("a damaged installation key was accepted");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
