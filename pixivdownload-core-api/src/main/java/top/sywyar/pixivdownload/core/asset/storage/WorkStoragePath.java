package top.sywyar.pixivdownload.core.asset.storage;

import java.io.File;
import java.nio.file.Path;

/** Preserves a download template's relative or absolute spelling through file publication. */
public final class WorkStoragePath {
    /** Root spelling selected by the current download. */
    public static final ScopedValue<Path> CONFIGURED_ROOT = ScopedValue.newInstance();

    /** 同一作品已经登记的文件，供后续发布沿用原存储位置。 */
    public static final ScopedValue<Path> EXISTING_OUTPUT = ScopedValue.newInstance();

    private WorkStoragePath() {}

    /**
     * Map a logical file path to its portable storage path.
     * @param file publication target
     * @param configuredRoot root as entered in the download template
     * @return slash-separated path
     */
    public static String of(Path file, Path configuredRoot) {
        Path path = file.toAbsolutePath().normalize();
        if (!configuredRoot.isAbsolute() && path.startsWith(configuredRoot.toAbsolutePath().normalize())) {
            path = Path.of("").toAbsolutePath().relativize(path);
        } else if (!file.isAbsolute()) {
            path = file.normalize();
        }
        String key = path.toString().replace(File.separatorChar, '/');
        if (!path.isAbsolute()) return key;
        if (key.startsWith("//")) return "UNC/" + key.substring(2);
        if (File.separatorChar == '\\') return Character.toUpperCase(key.charAt(0)) + key.substring(2);
        return key.substring(1);
    }
}
