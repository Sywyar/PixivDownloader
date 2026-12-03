package top.sywyar.pixivdownload.core.asset.storage;

import java.net.URI;
import java.nio.file.Path;
import java.util.Objects;

/**
 * 一个存储位置内的精确产物引用。位置 URI 的 scheme 选择引擎，位置与键共同标识产物。
 * @param location 稳定的位置标识，不含凭据、查询或片段
 * @param key 引擎解释的不透明对象键
 */
public record WorkStorageReference(URI location, String key) {
    /** 历史作品使用的本机文件命名空间。 */
    public static final URI FILESYSTEM = URI.create("file:/");

    /**
     * Validate the supplied storage values.
     * @param location 稳定的位置标识，不含凭据、查询或片段
     * @param key 引擎解释的不透明对象键
     */
    public WorkStorageReference {
        Objects.requireNonNull(location);
        if ((location.getRawAuthority() != null && (location.getHost() == null || location.getPort() != -1))
                || !location.isAbsolute() || location.isOpaque() || location.getUserInfo() != null
                || location.getQuery() != null || location.getFragment() != null)
            throw new IllegalArgumentException("Invalid work storage location");
        if (key == null || key.isEmpty()) throw new IllegalArgumentException("Missing work storage key");
    }

    /**
     * 保留历史文件的绝对 URI，包括卷或 UNC 共享，独立于默认下载目录。
     * @param file 已登记的本地文件
     * @return 保留原位置的文件引用
     */
    public static WorkStorageReference file(Path file) {
        Path path = file.toAbsolutePath().normalize();
        return new WorkStorageReference(FILESYSTEM, path.toUri().toASCIIString());
    }
}
