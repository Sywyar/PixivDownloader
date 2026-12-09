package top.sywyar.pixivdownload.core.asset.storage;

import java.io.File;
import java.nio.file.Path;

/** 发布作品时保留下载模板的相对或绝对路径写法。 */
public final class WorkStoragePath {
    /** 本次下载选定的根目录写法。 */
    public static final ScopedValue<Path> CONFIGURED_ROOT = ScopedValue.newInstance();

    /** 同一作品已经登记的文件，供后续发布沿用原存储位置。 */
    public static final ScopedValue<Path> EXISTING_OUTPUT = ScopedValue.newInstance();

    private WorkStoragePath() {}

    /**
     * 将逻辑文件路径转换为可移植的存储路径。
     * @param file 本次发布的目标文件
     * @param configuredRoot 下载模板中填写的根目录
     * @return 以斜杠分隔的路径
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
