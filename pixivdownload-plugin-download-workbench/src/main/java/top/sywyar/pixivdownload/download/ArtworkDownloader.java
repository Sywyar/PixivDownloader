package top.sywyar.pixivdownload.download;

import top.sywyar.pixivdownload.download.request.DownloadRequest;

import java.util.List;

/**
 * 单作品下载入口的窄接缝。
 *
 * <p>由 {@link ArtworkDownloadExecutor} 实现。让调度 / 自动化等上层功能只依赖这一个方法，
 * 而不必注入 {@code ArtworkDownloadExecutor} 本体（其依赖众多），既缩小耦合面又便于测试。
 * 默认入口仍是异步执行：实现会在调用线程先登记队列任务，再显式提交专用父执行器；调用方不应假设方法返回即下载完成。
 * 计划任务等需要严格等待落盘完成的后台流程使用 {@link #downloadImagesBlocking}。
 */
public interface ArtworkDownloader {

    /**
     * 异步下载单个作品的全部图片。语义与 {@link ArtworkDownloadExecutor#downloadImages} 完全一致。
     *
     * @param artworkId 作品 ID
     * @param title     作品标题（可为 Pixiv 原始标题，落库前会处理）
     * @param imageUrls 待下载的原图 URL 列表（动图场景由 {@code other} 内字段描述）
     * @param referer   请求 Referer（通常为 Pixiv 作品页）
     * @param other     下载附加参数（文件名模板、动图、收藏夹、R18 等）
     * @param cookie    本次下载使用的 Pixiv Cookie；可为 null（匿名 / 受限）
     * @param userUuid  任务跟踪的作用域标识，管理员提交时传 null
     */
    void downloadImages(Long artworkId, String title, List<String> imageUrls,
                        String referer, DownloadRequest.Other other, String cookie,
                        String userUuid);

    /**
     * 同步下载单个作品的全部图片，直到落盘、入库与后置 best-effort 动作结束后才返回。
     *
     * @return 服务完成且未进入顶层失败 / 取消分支时返回 {@code true}
     */
    boolean downloadImagesBlocking(Long artworkId, String title, List<String> imageUrls,
                                   String referer, DownloadRequest.Other other, String cookie,
                                   String userUuid);

    /**
     * 判定作品是否已下载（去重）。{@code verifyFiles=false} 时只查数据库记录；
     * {@code verifyFiles=true} 时还会核对已登记的全部页文件；缺失或为空视为未下载，
     * 检测错误向上传播，原记录保持不变，无记录时也不补登记。软删除记录仍由调用方决定是否重下。
     *
     * @return {@code true} 表示已下载、应跳过
     */
    boolean isArtworkDownloaded(long artworkId, boolean verifyFiles);

    /** 按作品和服务端执行 ID 取得此次下载的状态及后置动作结果。 */
    DownloadStatus getScheduleStatus(Long artworkId, String runIdentity);
}
