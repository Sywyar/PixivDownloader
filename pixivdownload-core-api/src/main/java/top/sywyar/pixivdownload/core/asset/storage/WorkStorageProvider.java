package top.sywyar.pixivdownload.core.asset.storage;

import java.io.IOException;
import java.net.URI;
import java.util.Optional;

/** 作品存储引擎在自己的插件上下文中贡献此同步能力。宿主验证作品归属与访问权后才调用。 */
public interface WorkStorageProvider {
    /** Declare the engine scheme on the feature plugin so users can select it before the backend starts. */
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE)
    @interface Protocol {
        /** {@return the same scheme as the running storage provider} */
        String value();
    }

    /** {@return 本引擎负责的位置 URI scheme} */
    String scheme();

    /**
     * Bind a configured destination to a durable location for new objects.
     * @param selector configured location, possibly without a bucket
     * @return location to retain with the work record
     * @throws IOException configuration cannot be used
     */
    default URI writeLocation(URI selector) throws IOException { return selector; }

    /**
     * 查询对象大小和版本。只有确定对象缺失时返回空。
     * @param ref 已登记的作品文件引用
     * @return 对象缺失时为空，否则返回长度和版本
     * @throws IOException 文件、引擎调用或处理失败
     */
    Optional<WorkStorageMetadata> stat(WorkStorageReference ref) throws IOException;

    /**
     * Open the specified version for one synchronous read. Supply a local file for file-only consumers,
     * or an input stream positioned at the requested offset. The engine closes its stream on return.
     * @param ref 已登记的作品文件引用
     * @param version 必须匹配的对象版本
     * @param request 仅在当前调用有效的读取请求
     * @throws IOException 文件、引擎调用或处理失败
     */
    void read(WorkStorageReference ref, String version, WorkStorageRead request) throws IOException;

    /**
     * 将完整的写入与删除意图和业务记录一起发布。失败保留可恢复状态。
     * @param location 不含凭据的存储位置
     * @param changes 本次待发布的完整文件变更
     * @param commit 在记录事务内执行的提交操作
     * @throws IOException 文件、引擎调用或处理失败
     */
    void publish(URI location, WorkStorageChanges changes, WorkStorageCommit commit) throws IOException;

    /**
     * 宿主核验并登记目标副本后，清理迁移源。对象已经删除时重试也应成功。
     * 使用延迟删除或独立索引的提供方须在返回前释放该对象的归属，且实际删除时仍须防止误删校验后改写的内容。
     * @param ref 源对象原始物理引用，不受当前默认位置影响
     * @param sha256 已保存在目标位置的内容摘要
     * @throws IOException 源已变化，或未能完成清理
     */
    default void removeVerified(WorkStorageReference ref, String sha256) throws IOException {
        if (sha256 == null || !sha256.matches("[a-fA-F0-9]{64}")) throw new IllegalArgumentException("Invalid source digest");
        if (stat(ref).isEmpty()) return;
        WorkStorageCommit.publish(this, ref.location(), new WorkStorageChanges(java.util.Map.of(), java.util.Set.of(ref.key()),
                java.util.Set.of(), java.util.Map.of(ref.key(), sha256)), () -> {});
    }
}
