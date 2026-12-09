package top.sywyar.pixivdownload.core.asset.storage;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Optional;

/** 访问已发布的作品文件。调用方在读取前检查文件归属和访问权限。 */
public interface WorkStorageAccess {
    /**
     * 解析托管路径已登记的存储对象。
     * @param path 作品文件的逻辑路径
     * @return 远端引用，本地文件返回空
     */
    default Optional<WorkStorageReference> registered(java.nio.file.Path path) { return Optional.empty(); }

    /**
     * {@return 指定位置和键的元数据，对象缺失时返回空}
     * @param reference 已登记的作品文件引用
     * @throws IOException 文件、引擎调用或处理失败
     */
    Optional<WorkStorageMetadata> stat(WorkStorageReference reference) throws IOException;

    /**
     * 打开当前版本。返回的流由调用方关闭。
     * @param reference 已登记的作品文件引用
     * @return 由调用方关闭的读取流
     * @throws IOException 文件、引擎调用或处理失败
     */
    InputStream open(WorkStorageReference reference) throws IOException;

    /**
     * 将当前版本交给同步处理函数，以只读方式访问。
     * @param <T> 处理结果类型
     * @param reference 已登记的作品文件引用
     * @param processor 在当前线程使用只读文件的处理函数
     * @return 处理函数的结果
     * @throws IOException 文件、引擎调用或处理失败
     */
    <T> T withFile(WorkStorageReference reference, WorkStorageRead.FileAction<T> processor) throws IOException;

    /**
     * 将先前选定的版本交给同步处理函数，以只读方式访问。
     * @param <T> 处理结果类型
     * @param reference 已登记的作品文件引用
     * @param expected 调用方选定的对象元数据
     * @param processor 同步使用只读文件的处理函数
     * @return 处理函数的结果
     * @throws IOException 无法读取选定版本
     */
    default <T> T withFile(WorkStorageReference reference, WorkStorageMetadata expected,
                           WorkStorageRead.FileAction<T> processor) throws IOException {
        return withFile(reference, file -> {
            if (stat(reference).filter(expected::equals).isEmpty()) throw new IOException("Work storage object changed");
            return processor.apply(file);
        });
    }

    /**
     * 在发布或删除存储对象时一并更新所属数据库记录。
     * @param location 不含凭据的存储位置
     * @param changes 本次待发布的完整文件变更
     * @param records 同步保存业务记录的操作
     * @throws IOException 文件、引擎调用或处理失败
     */
    void publish(URI location, WorkStorageChanges changes, Runnable records) throws IOException;
}
