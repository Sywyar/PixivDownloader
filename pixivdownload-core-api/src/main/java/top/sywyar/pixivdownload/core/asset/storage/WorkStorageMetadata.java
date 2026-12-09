package top.sywyar.pixivdownload.core.asset.storage;

/**
 * 已发布的存储对象。
 * @param length 字节总数
 * @param version 引擎用于条件读取的不透明版本
 */
public record WorkStorageMetadata(long length, String version) {
    /**
     * 校验存储对象声明的值。
     * @param length 字节总数
     * @param version 引擎用于条件读取的不透明版本
     */
    public WorkStorageMetadata {
        if (length < 0 || version == null || version.isEmpty())
            throw new IllegalArgumentException("Missing work storage metadata");
    }
}
