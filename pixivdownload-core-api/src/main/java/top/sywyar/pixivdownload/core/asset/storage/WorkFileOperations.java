package top.sywyar.pixivdownload.core.asset.storage;

import top.sywyar.pixivdownload.core.asset.FileTransactionService;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;

/** 已登记作品路径的兼容入口。调用者先核验文件归属，再经作品引擎发布或删除。 */
public interface WorkFileOperations extends FileTransactionService {
    /** 作品文件事务的注入限定符；其它应用数据继续使用原文件事务。 */
    String MANAGED = "workStorageTransactions";

    /** 检查单个产物的已登记位置。
     * @param path 产物的逻辑路径
     * @return 路径是否已登记在远端存储 */
    default boolean registered(Path path) { return false; }

    /** 列出目录下已登记在远端的文件。
     * @param directory 作品逻辑目录
     * @return 目录下已登记的远端文件 */
    default java.util.List<Path> registeredBelow(Path directory) { return java.util.List.of(); }

    /**
     * 判断目录下是否有远程存储登记。
     * @param directory 作品逻辑目录
     * @return 是否至少登记了一个远程文件
     */
    default boolean hasRegisteredBelow(Path directory) { return !registeredBelow(directory).isEmpty(); }

    /**
     * 发布已完成的作品文件以及关联的业务记录。
     * @param writes 目标文件及对应的暂存文件
     * @param records 同步保存业务记录的操作
     * @throws IOException 文件、引擎调用或处理失败
     */
    default void publishFiles(Map<Path, Path> writes, Runnable records) throws IOException {
        changeFiles(writes, java.util.List.of(), records);
    }

    /**
     * 保留旧文件直至业务记录提交。
     * @param files 已核验归属的文件
     * @param records 同步保存业务记录的操作
     * @return 成功完成时返回 true
     */
    boolean deleteAtomically(Collection<Path> files, Runnable records);

    /**
     * 删除前复核实际归档字节的 SHA-256。
     * @param archived 归档来源及已写入归档的 SHA-256
     * @param records 同步保存业务记录的操作
     * @return 成功完成时返回 true
     */
    boolean deleteArchivedFiles(Map<Path, String> archived, Runnable records);
}
