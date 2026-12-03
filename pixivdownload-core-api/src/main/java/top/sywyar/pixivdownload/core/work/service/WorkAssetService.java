package top.sywyar.pixivdownload.core.work.service;

import top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference;
import top.sywyar.pixivdownload.core.work.model.LocalWorkAsset;
import top.sywyar.pixivdownload.core.work.model.WorkAssetFile;
import top.sywyar.pixivdownload.core.work.model.WorkType;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 本地资产核心接口：插件按 {@code (WorkType, workId)} 访问作品落在磁盘上的文件
 * （原图 / 缩略图 / 文件层删除），不再直接依赖下载侧实现类。
 *
 * <p>纯文件层视角，不参与查询层的软删除三态：作品行是否软删不影响文件解析，
 * 可见性判定由 {@link WorkVisibilityService}、存量三态由查询接口各自承担。
 *
 * <p>没有稳定页号的作品类型可以在单次 {@link #findAsset} 快照内使用从 0 开始的临时索引；
 * 调用方不得持久化该索引，也不得用它关联两次独立快照。本契约不承诺任何作品类型的物理目录、
 * 文件名、迁移方式或递归删除守卫，这些布局细节由实际资产 owner 保持私有。
 */
public interface WorkAssetService {

    /**
     * 所选作品表示的访问位置与格式。
     * @param reference 该版本的作品存储位置及对象键
     * @param extension 表示格式的扩展名
     */
    record StoredFile(WorkStorageReference reference, String extension) {
        static StoredFile fromFile(WorkAssetFile file) {
            return new StoredFile(WorkStorageReference.file(file.path()), file.extension());
        }
    }

    /**
     * {@return 已登记的原始产物}
     * @param type 作品类型
     * @param id 作品标识
     * @param page 从零开始的页号
     */
    default Optional<StoredFile> originalContent(WorkType type, long id, int page) {
        return rawFile(type, id, page).map(StoredFile::fromFile);
    }

    /**
     * {@return 适于展示的产物，ZIP 预览使用默认缩略图}
     * @param type 作品类型
     * @param id 作品标识
     * @param page 从零开始的页号
     * @throws IOException 文件、引擎调用或处理失败
     */
    default Optional<StoredFile> previewContent(WorkType type, long id, int page) throws IOException {
        var preview = previewFile(type, id, page);
        if (preview.isPresent() && "zip".equalsIgnoreCase(preview.get().extension())) {
            preview = thumbnail(type, id, page);
        }
        return preview.map(StoredFile::fromFile);
    }

    /**
     * {@return 指定尺寸和裁剪方式的缩略图}
     * @param type 作品类型
     * @param id 作品标识
     * @param page 从零开始的页号
     * @param size 预览图最长边
     * @param cover 是否生成正方形封面
     * @throws IOException 文件、引擎调用或处理失败
     */
    default Optional<StoredFile> thumbnailContent(WorkType type, long id, int page, int size, boolean cover) throws IOException {
        return (cover ? coverThumbnail(type, id, page, size) : thumbnail(type, id, page, size)).map(StoredFile::fromFile);
    }

    /** 同卷发布临时文件需要的 ASCII 文件名长度预算，下载路径预检必须保留。 */
    int PUBLICATION_TEMPORARY_NAME_LENGTH = 64;

    /**
     * 核对当前登记的正文 / 全部页面及已登记资源，缺失不修改历史。
     * @param workType 作品类型
     * @param workId 作品标识
     * @return 登记产物完整时返回 {@code true}；缺失或不支持检查时返回 {@code false}
     */
    default boolean hasCompleteFiles(WorkType workType, long workId) { return false; }

    /**
     * 枚举导出并删除作品前必须进入归档的所有源文件，包括已登记但可能缺失的产物。
     * 调用方必须中止不完整归档的删源，并在作品锁内复核当前清单。
     * @param type 作品类型
     * @param workId 作品标识
     * @return 完整归档需要的文件路径
     * @throws UnsupportedOperationException 宿主不能提供完整清单
     */
    default List<Path> archiveSources(WorkType type, long workId) {
        throw new UnsupportedOperationException("Archive source inventory is unavailable");
    }

    /**
     * 发布暂存产物并在同一主库事务保存记录；失败回滚，无法复原时保留备份。
     * @param workType 作品类型
     * @param workId 作品标识
     * @param stagedByTarget 目标文件到对应暂存文件的映射
     * @param commitRecord 文件发布后在主库事务中同步执行的记录保存操作
     * @throws IOException 文件发布或恢复失败
     */
    default void publishFiles(WorkType workType, long workId, Map<Path, Path> stagedByTarget,
                              Runnable commitRecord) throws IOException {
        throw new UnsupportedOperationException("File publication is unavailable");
    }

    /**
     * 外部登记的文件只供读取；删除记录不删除文件，媒体维护不得修改文件。
     * @param workType 作品类型
     * @param workId 作品 ID
     * @return 当前记录是否引用外部只读文件
     */
    default boolean isReadOnly(WorkType workType, long workId) { return false; }


    /**
     * 解析单个作品的本地资产概览（目录、声明页数、各页实际存在的文件）。
     * 作品无下载记录时返回 {@link Optional#empty()}。
     *
     * @param workType 工作类型
     * @param workId 作品标识
     * @return 匹配的可选值
     */
    Optional<LocalWorkAsset> findAsset(WorkType workType, long workId);

    /**
     * 只读查找默认尺寸且仍有效的已有缩略图；不得生成文件或刷新缓存。
     * @param workType 作品类型
     * @param workId 作品标识
     * @param page 页码
     * @return 已有缩略图；缺失或已过期时为空
     * @throws IOException 文件状态读取失败
     */
    Optional<WorkAssetFile> existingThumbnail(WorkType workType, long workId, int page) throws IOException;

    /**
     * 取指定页的缩略图文件（必要时生成并写入缩略图缓存）。
     * 作品不存在、页号越界或缩略图源不可得时返回 {@link Optional#empty()}。
     *
     * @throws IOException 缩略图生成 / 缓存写入失败
     * @param workType 工作类型
     * @param workId 作品标识
     * @param page 页码
     * @return 匹配的可选值
     */
    Optional<WorkAssetFile> thumbnail(WorkType workType, long workId, int page) throws IOException;

    /**
     * 按展示区域所需的最长边生成预览；实现可合并相近尺寸并限制预览预算。
     *
     * @param workType 工作类型
     * @param workId 作品标识
     * @param page 页码
     * @param maximumEdge 展示区域所需的最长边像素数
     * @return 可用的缩略图文件
     * @throws IOException 缩略图生成失败
     */
    default Optional<WorkAssetFile> thumbnail(WorkType workType, long workId, int page, int maximumEdge) throws IOException {
        return thumbnail(workType, workId, page);
    }

    /**
     * 生成中心裁剪的正方形封面；核心资产实现负责缓存，不修改原文件。
     * @param workType 作品类型
     * @param workId 作品标识
     * @param page 页码
     * @param maximumEdge 最大封面边长，实现可合并尺寸并限制预算
     * @return 封面文件；作品、源文件或该类型的封面能力不可用时为空
     * @throws IOException 生成或缓存写入失败
     */
    default Optional<WorkAssetFile> coverThumbnail(WorkType workType, long workId, int page, int maximumEdge) throws IOException {
        return Optional.empty();
    }

    /**
     * 取指定页保留的原文件或可用的转换产物。作品不存在、页号越界或产物缺失时返回 {@link Optional#empty()}。
     *
     * @param workType 工作类型
     * @param workId 作品标识
     * @param page 页码
     * @return 用于导出的文件
     */
    Optional<WorkAssetFile> rawFile(WorkType workType, long workId, int page);

    /**
     * 取用于展示的页文件。插画优先选择可播放或可显示的媒体，必要时回退到已保存的缩略图。
     * @param workType 工作类型
     * @param workId 作品标识
     * @param page 从零开始的页码
     * @return 可用于展示的本地文件
     */
    default Optional<WorkAssetFile> previewFile(WorkType workType, long workId, int page) {
        return rawFile(workType, workId, page);
    }

    /**
     * 删除作品在磁盘上的全部留存文件（各页图片与缩略图、缩略图缓存、独占空目录）。
     *
     * @return {@code true} 表示所有尝试的删除都成功（含「没有可删的文件 / 无下载记录」），
     *         调用方可以继续数据库侧清理；{@code false} 表示有文件因锁定 / 权限不足等
     *         原因删除失败，调用方必须中止数据库清理以避免与磁盘状态不一致
     * @param workType 工作类型
     * @param workId 作品标识
     */
    boolean deleteLocalFiles(WorkType workType, long workId);

}
