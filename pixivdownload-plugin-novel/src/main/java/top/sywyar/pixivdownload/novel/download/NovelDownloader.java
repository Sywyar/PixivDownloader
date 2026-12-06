package top.sywyar.pixivdownload.novel.download;

import top.sywyar.pixivdownload.novel.request.NovelDownloadRequest;

/**
 * 小说下载入口的窄接缝。
 *
 * <p>由 {@link NovelDownloadService} 实现。让调度 / 自动化等上层功能只依赖这一个方法，
 * 而不必注入 {@code NovelDownloadService} 本体（其依赖众多）。与 {@code download/} 的
 * 与插画下载执行入口对称。
 * 默认入口仍是异步执行：实现会在调用线程先登记队列任务，再显式提交专用父执行器；调用方不应假设方法返回即下载完成。
 * 计划任务等需要严格等待落盘完成的后台流程使用 {@link #downloadBlocking}。
 */
public interface NovelDownloader {

    /**
     * 异步下载单本小说。语义与 {@link NovelDownloadService#download} 完全一致：
     * {@code request} 必须已带好正文 markup（{@link NovelDownloadRequest#getContent()}）与
     * 元数据（{@link NovelDownloadRequest.Other}）。
     *
     * @param request  含 novelId / title / content / cookie / other 的下载请求
     * @param userUuid 任务跟踪的作用域标识，管理员提交时传 null
     */
    void download(NovelDownloadRequest request, String userUuid);

    /**
     * 同步下载单本小说，直到落盘、入库与后置 best-effort 动作结束后才返回。
     *
     * @return 服务完成且未进入顶层失败 / 取消分支时返回 {@code true}
     */
    boolean downloadBlocking(NovelDownloadRequest request, String userUuid);

    /** 按作品和服务端执行 ID 取得此次下载的状态及后置动作结果。 */
    NovelDownloadStatus getScheduleStatus(Long novelId, String runIdentity);
}
