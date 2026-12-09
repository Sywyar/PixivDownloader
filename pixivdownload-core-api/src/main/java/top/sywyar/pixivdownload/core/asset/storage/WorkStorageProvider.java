package top.sywyar.pixivdownload.core.asset.storage;

import java.io.IOException;
import java.net.URI;
import java.util.Optional;

/** 作品存储引擎在自己的插件上下文中贡献此同步能力。宿主验证作品归属与访问权后才调用。 */
public interface WorkStorageProvider {
    /** 在功能插件入口声明存储协议，使用户可在后端启动前选择此引擎。 */
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE)
    @interface Protocol {
        /** {@return 与运行中存储引擎一致的协议名} */
        String value();
    }

    /** {@return 本引擎负责的位置 URI scheme} */
    String scheme();

    /**
     * 将配置中的目标解析为新对象使用的持久存储位置。
     * @param selector 配置中的位置，可不含桶名
     * @return 随作品记录保存的位置
     * @throws IOException 无法使用此配置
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
     * 同步读取一次指定版本。只接受文件的调用方使用本地文件，
     * 其他调用方可使用已定位到请求偏移量的输入流。引擎在返回前关闭自己打开的流。
     * 当 {@link WorkStorageRead#requiresStorageRead()} 为真时，本次调用必须从存储介质读取指定版本，
     * 包括空对象。无法读取时抛出 {@link IOException}。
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
     * 提交迁移前重新核验已发布的源对象。
     * 提供方保存了属主或摘要记录时，还须用当前源对象复核这些记录。
     * @param ref 原始物理引用
     * @param expected 复制前选定的源版本及长度
     * @param sha256 已复制内容的 SHA-256
     * @return 已复制的源版本是否仍有效
     * @throws IOException 无法访问存储
     */
    default boolean isMigrationSourceCurrent(WorkStorageReference ref, WorkStorageMetadata expected, String sha256) throws IOException {
        return stat(ref).filter(expected::equals).isPresent();
    }

    /**
     * 宿主核验并登记目标副本后，清理迁移源。对象已经删除时重试也应成功。
     * 提供方可释放归属并持久保留删除意图。实际删除只能发生在宿主调用本方法期间，且须防止删除校验后改写的对象。
     * 只有 {@link #publish} 能在当次调用内完成实际删除的提供方才可使用默认实现。若发布会延迟删除，提供方必须覆盖本方法。
     * 清理失败时须抛出受控的 {@link IOException}，由宿主重新核验目标后重试。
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
