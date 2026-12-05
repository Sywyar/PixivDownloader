package top.sywyar.pixivdownload.core.asset.storage;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Optional;

/** Access to published work media. Callers resolve work membership and authorization before reading. */
public interface WorkStorageAccess {
    /**
     * Resolve a managed path to its registered storage object.
     * @param path logical path of the work file
     * @return remote reference, or empty for a local file
     */
    default Optional<WorkStorageReference> registered(java.nio.file.Path path) { return Optional.empty(); }

    /**
     * {@return metadata of the selected location and key, or empty for a missing object}
     * @param reference 已登记的作品文件引用
     * @throws IOException 文件、引擎调用或处理失败
     */
    Optional<WorkStorageMetadata> stat(WorkStorageReference reference) throws IOException;

    /**
     * Open the current version. The caller closes the returned stream.
     * @param reference 已登记的作品文件引用
     * @return 由调用方关闭的读取流
     * @throws IOException 文件、引擎调用或处理失败
     */
    InputStream open(WorkStorageReference reference) throws IOException;

    /**
     * Supply the current version to a synchronous, read-only file processor.
     * @param <T> 处理结果类型
     * @param reference 已登记的作品文件引用
     * @param processor 在当前线程使用只读文件的处理函数
     * @return 处理函数的结果
     * @throws IOException 文件、引擎调用或处理失败
     */
    <T> T withFile(WorkStorageReference reference, WorkStorageRead.FileAction<T> processor) throws IOException;

    /**
     * Supply the previously selected version to a synchronous, read-only file processor.
     * @param <T> processor result type
     * @param reference registered work file
     * @param expected metadata selected by the caller
     * @param processor synchronous consumer of the read-only file
     * @return the processor result
     * @throws IOException the selected version is unavailable
     */
    default <T> T withFile(WorkStorageReference reference, WorkStorageMetadata expected,
                           WorkStorageRead.FileAction<T> processor) throws IOException {
        return withFile(reference, file -> {
            if (stat(reference).filter(expected::equals).isEmpty()) throw new IOException("Work storage object changed");
            return processor.apply(file);
        });
    }

    /**
     * Publish or delete objects together with their owning database records.
     * @param location 不含凭据的存储位置
     * @param changes 本次待发布的完整文件变更
     * @param records 同步保存业务记录的操作
     * @throws IOException 文件、引擎调用或处理失败
     */
    void publish(URI location, WorkStorageChanges changes, Runnable records) throws IOException;
}
