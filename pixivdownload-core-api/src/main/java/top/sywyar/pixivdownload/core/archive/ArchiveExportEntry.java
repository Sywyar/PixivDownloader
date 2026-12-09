package top.sywyar.pixivdownload.core.archive;

import top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference;

import java.nio.file.Path;
import java.util.Arrays;

/**
 * 一个待写入归档的文件或内存字节条目。
 *
 * @param sourcePath 归档条目的来源文件路径
 * @param entryName 归档内的相对条目名
 * @param bytes 直接写入归档的字节内容
 * @param workId 条目所属作品的标识
 * @param sourceReference 已选定的物理引用，为 null 时按来源路径解析
 */
public record ArchiveExportEntry(Path sourcePath, String entryName, byte[] bytes, Long workId,
                                 WorkStorageReference sourceReference) {

    /**
     * 创建 {@code ArchiveExportEntry} 实例。
     *
     * @param sourcePath 来源路径
     * @param entryName 条目名称
     * @param bytes 字节数
     * @param workId 作品标识
     * @param sourceReference 已选定的物理文件引用
     */
    public ArchiveExportEntry {
        if (sourceReference != null && (sourcePath == null || bytes != null
                || !WorkStorageReference.file(sourcePath).equals(sourceReference)))
            throw new IllegalArgumentException("Expected the selected external file");
        bytes = copy(bytes);
    }

    /**
     * Create an entry from inline bytes or a path that the host resolves during export.
     * @param sourcePath source path
     * @param entryName relative archive entry name
     * @param bytes inline content
     * @param workId owning work ID
     */
    public ArchiveExportEntry(Path sourcePath, String entryName, byte[] bytes, Long workId) {
        this(sourcePath, entryName, bytes, workId, null);
    }

    /**
     * Select the registered external file as the physical source of an archive entry.
     * @param sourcePath physical file path
     * @param entryName relative archive entry name
     * @param workId owning work ID
     * @return the file entry
     */
    public static ArchiveExportEntry externalFile(Path sourcePath, String entryName, Long workId) {
        return new ArchiveExportEntry(sourcePath, entryName, null, workId, WorkStorageReference.file(sourcePath));
    }

    /**
     * 返回字节数。
     *
     * @return 返回的字节数据
     */
    @Override
    public byte[] bytes() {
        return copy(bytes);
    }

    /**
     * 执行文件并返回结果。
     *
     * @param sourcePath 来源路径
     * @param entryName 条目名称
     * @return 方法返回的 {@code ArchiveExportEntry} 实例
     */
    public static ArchiveExportEntry file(Path sourcePath, String entryName) {
        return file(sourcePath, entryName, null);
    }

    /**
     * 执行文件并返回结果。
     *
     * @param sourcePath 来源路径
     * @param entryName 条目名称
     * @param workId 作品标识
     * @return 方法返回的 {@code ArchiveExportEntry} 实例
     */
    public static ArchiveExportEntry file(Path sourcePath, String entryName, Long workId) {
        return new ArchiveExportEntry(sourcePath, entryName, null, workId);
    }

    /**
     * 执行字节数并返回结果。
     *
     * @param entryName 条目名称
     * @param bytes 字节数
     * @return 方法返回的 {@code ArchiveExportEntry} 实例
     */
    public static ArchiveExportEntry bytes(String entryName, byte[] bytes) {
        return new ArchiveExportEntry(null, entryName, bytes, null);
    }

    private static byte[] copy(byte[] source) {
        return source == null ? null : Arrays.copyOf(source, source.length);
    }
}
