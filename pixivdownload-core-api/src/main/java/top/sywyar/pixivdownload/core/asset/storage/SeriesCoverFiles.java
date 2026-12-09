package top.sywyar.pixivdownload.core.asset.storage;

import top.sywyar.pixivdownload.core.work.model.WorkType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/** 系列封面的逻辑路径以及带数据库登记的暂存发布。 */
public final class SeriesCoverFiles {
    private SeriesCoverFiles() {}

    /**
     * 解析已登记的系列目录，旧记录缺失目录时使用历史布局。
     * @param type 系列的作品类型
     * @param id 系列 ID
     * @param storedFolder 数据库解码后的目录
     * @param root 配置的下载根
     * @return 规范化的系列目录
     */
    public static Path folder(WorkType type, long id, String storedFolder, String root) {
        String name = Objects.requireNonNullElse(type, WorkType.NOVEL).name().toLowerCase(Locale.ROOT) + "-series-" + id;
        if (storedFolder == null || storedFolder.isBlank()) return Path.of(root).toAbsolutePath().normalize().resolve(name);
        Path directory = Path.of(storedFolder);
        if (!directory.isAbsolute() || !directory.equals(directory.normalize()))
            throw new IllegalStateException("Invalid series cover directory");
        return directory;
    }

    /**
     * 从受支持的已登记图片格式定位封面。
     * @param folder 系列目录
     * @param extension 数据库或下载器提供的扩展名
     * @return 封面的逻辑路径
     */
    public static Path file(Path folder, String extension) {
        if (!Set.of("jpg", "jpeg", "png", "gif", "webp").contains(extension.toLowerCase(Locale.ROOT)))
            throw new IllegalStateException("Invalid series cover format");
        return folder.resolve("cover." + extension);
    }

    /**
     * 下载至独立暂存目录，使用作品存储发布并原子保存对应格式的数据库记录。
     * @param stagingRoot 运行期暂存目录
     * @param folder 逻辑目标目录
     * @param download 在给定暂存目录中下载封面，返回已验证格式或 null
     * @param operations 宿主作品存储事务
     * @param record 与封面发布一同提交的记录更新
     * @return 是否成功发布封面
     * @throws IOException 暂存、发布或清理失败
     */
    public static boolean publish(Path stagingRoot, Path folder, Function<Path, String> download,
                                  WorkFileOperations operations, Consumer<String> record) throws IOException {
        Path stage = Files.createTempDirectory(Files.createDirectories(stagingRoot), "cover-");
        try {
            String extension = download.apply(stage);
            if (extension == null) return false;
            Path target = file(folder, extension);
            operations.changeFiles(Map.of(target, file(stage, extension)), Set.of(), Set.of(target),
                    () -> record.accept(extension));
            return true;
        } finally {
            try (var files = Files.newDirectoryStream(stage)) {
                for (Path child : files) Files.delete(child);
            }
            Files.delete(stage);
        }
    }
}
