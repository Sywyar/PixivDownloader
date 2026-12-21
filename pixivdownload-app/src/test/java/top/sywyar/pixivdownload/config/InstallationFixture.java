package top.sywyar.pixivdownload.config;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** 每个临时安装目录独占安装身份，切换和还原目录时都丢弃上一份进程缓存。 */
public final class InstallationFixture implements AutoCloseable {
    private final Map<String, String> previous = new HashMap<>();

    public InstallationFixture(Path data) {
        this(Map.of(RuntimeFiles.DATA_DIR_PROPERTY, data.toString()));
    }

    public InstallationFixture(Map<String, String> properties) {
        properties.forEach((key, value) -> previous.put(key, System.setProperty(key, value)));
        InstallIdentity.resetForTests();
    }

    @Override public void close() {
        previous.forEach((key, value) -> {
            if (value == null) System.clearProperty(key);
            else System.setProperty(key, value);
        });
        InstallIdentity.resetForTests();
    }
}
