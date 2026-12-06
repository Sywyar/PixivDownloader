package top.sywyar.pixivdownload.novel.download;

import lombok.extern.slf4j.Slf4j;
import top.sywyar.pixivdownload.core.pixiv.PixivCoverUrlResolver;
import top.sywyar.pixivdownload.core.pixiv.PixivImageDownloader;
import top.sywyar.pixivdownload.core.pixiv.PixivImageTransferObserver;
import top.sywyar.pixivdownload.plugin.api.download.task.DownloadTaskProgress;
import top.sywyar.pixivdownload.i18n.MessageResolver;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** 下载小说封面和正文内嵌图片，受共享传输预算约束；图片映射随正文统一发布。 */
@Slf4j
final class NovelDownloadMediaDownloader {

    /** 单本小说最多下载多少张内嵌图，避免极端情况吃满磁盘。 */
    private static final int MAX_EMBEDDED_IMAGES_PER_NOVEL = 200;

    private final PixivImageDownloader pixivImageDownloader;
    private final MessageResolver messages;
    private final top.sywyar.pixivdownload.core.database.DatabaseAvailability database;

    NovelDownloadMediaDownloader(
                                 PixivImageDownloader pixivImageDownloader,
                                 MessageResolver messages, top.sywyar.pixivdownload.core.database.DatabaseAvailability database) {
        this.pixivImageDownloader = pixivImageDownloader;
        this.messages = messages;
        this.database = database;
    }

    /**
     * 扫描 raw 中出现的 {@code [uploadedimage:id]}，逐张下载至 {@code {downloadPath}/embed_{id}.{ext}}，
     * 返回成功取得的映射，由正文发布事务统一保存。
     * Best-effort：单张失败不抛异常；URL 缺失或非 pximg.net 一律跳过。
     *
     * @return id → 实际落盘扩展名的映射（仅成功的条目）。
     */
    Map<String, String> downloadEmbeddedImages(long novelId, String rawContent,
                                               Map<String, String> urlMap,
                                               Path downloadPath, String cookie,
                                               NovelDownloadStatus status,
                                               AtomicLong remainingImageBytes, Consumer<DownloadTaskProgress> reportProgress) {
        Set<String> ids = NovelMarkupParser.findUploadedImageIds(rawContent);
        if (ids.isEmpty() || urlMap == null || urlMap.isEmpty()) {
            // 没有占位符或者前端没传 URL（可能为公开 API 限制等），直接跳过
            return Map.of();
        }
        // 实际会尝试下载的张数（有 URL 的占位符，受预算上限约束），用于进度展示
        int plannedTotal = 0;
        for (String id : ids) {
            String url = urlMap.get(id);
            if (url != null && !url.isBlank()) plannedTotal++;
        }
        plannedTotal = Math.min(plannedTotal, MAX_EMBEDDED_IMAGES_PER_NOVEL);
        if (status != null) {
            status.setStage("downloading-images");
            status.setEmbeddedTotal(plannedTotal);
            status.setEmbeddedDone(0);
            if (plannedTotal > 0) reportProgress.accept(new DownloadTaskProgress(DownloadTaskProgress.Unit.IMAGES, 0, plannedTotal));
        }
        Map<String, String> success = new LinkedHashMap<>();
        URI referer = novelPageReferer(novelId);
        int budget = MAX_EMBEDDED_IMAGES_PER_NOVEL;
        for (String id : ids) {
            ensureNotCancelled(status);
            if (remainingImageBytes.get() <= 0) {
                break;
            }
            if (budget-- <= 0) {
                log.warn("novel embedded image budget exhausted: novelId={}", novelId);
                break;
            }
            String url = urlMap.get(id);
            if (url == null || url.isBlank()) continue;
            String ext = downloadOneEmbeddedImage(
                    novelId, id, url, referer, downloadPath, cookie, status, remainingImageBytes);
            if (ext != null) success.put(id, ext);
            if (status != null) {
                status.setEmbeddedDone(status.getEmbeddedDone() + 1);
                reportProgress.accept(new DownloadTaskProgress(DownloadTaskProgress.Unit.IMAGES, status.getEmbeddedDone(), plannedTotal));
            }
        }
        if (!success.isEmpty()) {
            log.info("novel embedded images downloaded: novelId={}, count={}/{}", novelId, success.size(), ids.size());
        }
        return success;
    }

    /**
     * 下载小说封面到 {@code {downloadPath}/{baseName}_thumb.{ext}}。
     * Best-effort：URL 缺失、host 非 .pximg.net、网络失败一律返回 null，调用方据此把 cover_ext 置 NULL。
     */
    String downloadCover(long novelId, String coverUrl, Path downloadPath, String baseName, String cookie,
                         NovelDownloadStatus status, AtomicLong remainingImageBytes, Consumer<DownloadTaskProgress> reportProgress) {
        if (coverUrl == null || coverUrl.isBlank()) return null;
        URI referer = novelPageReferer(novelId);
        for (String candidateUrl : PixivCoverUrlResolver.downloadCandidates(coverUrl)) {
            ensureNotCancelled(status);
            String ext = downloadCoverCandidate(
                    novelId, candidateUrl, referer, downloadPath, baseName, cookie, status, remainingImageBytes, reportProgress);
            if (ext != null) {
                return ext;
            }
        }
        return null;
    }

    private String downloadCoverCandidate(long novelId, String coverUrl, URI referer, Path downloadPath,
                                          String baseName, String cookie,
                                          NovelDownloadStatus status, AtomicLong remainingImageBytes, Consumer<DownloadTaskProgress> reportProgress) {
        URI uri;
        try {
            uri = URI.create(coverUrl);
        } catch (IllegalArgumentException e) {
            log.warn("Novel cover skipped: novelId={}, reason=malformed-url", novelId);
            return null;
        }
        String host = uri.getHost();
        if (host == null || !host.endsWith(".pximg.net")) {
            log.warn("Novel cover skipped: novelId={}, reason=unsupported-host", novelId);
            return null;
        }
        Path targetStem = downloadPath.resolve(baseName + "_thumb");
        try {
            String extension = downloadImageWithinBudget(
                    uri,
                    referer,
                    targetStem,
                    cookie,
                    coverTransferObserver(status, reportProgress),
                    remainingImageBytes);
            if (extension != null) {
                return extension;
            }
            log.warn("Novel cover download unsuccessful: novelId={}", novelId);
            return null;
        } catch (java.util.concurrent.CancellationException
                 | top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException stopped) {
            throw stopped;
        } catch (Exception e) {
            log.warn("Novel cover download failed: novelId={}, errorType={}", novelId, e.getClass().getSimpleName());
            return null;
        }
    }

    private String downloadOneEmbeddedImage(long novelId, String imageId, String url, URI referer,
                                            Path downloadPath, String cookie,
                                            NovelDownloadStatus status, AtomicLong remainingImageBytes) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            log.warn("Novel embedded image skipped: novelId={}, imageId={}, reason=malformed-url", novelId, imageId);
            return null;
        }
        String host = uri.getHost();
        if (host == null || !host.endsWith(".pximg.net")) {
            log.warn("Novel embedded image skipped: novelId={}, imageId={}, reason=unsupported-host", novelId, imageId);
            return null;
        }
        Path targetStem = downloadPath.resolve("embed_" + imageId);
        try {
            String extension = downloadImageWithinBudget(
                    uri,
                    referer,
                    targetStem,
                    cookie,
                    cancellationObserver(status),
                    remainingImageBytes);
            if (extension != null) {
                return extension;
            }
            log.warn("novel embed image non-2xx: novelId={}, id={}", novelId, imageId);
            return null;
        } catch (java.util.concurrent.CancellationException
                 | top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException stopped) {
            throw stopped;
        } catch (Exception e) {
            log.warn("Novel embedded image download failed: novelId={}, imageId={}, errorType={}",
                    novelId, imageId, e.getClass().getSimpleName());
            return null;
        }
    }

    private static URI novelPageReferer(long novelId) {
        return URI.create("https://www.pixiv.net/novel/show.php?id=" + novelId);
    }

    private PixivImageTransferObserver coverTransferObserver(NovelDownloadStatus status, Consumer<DownloadTaskProgress> reportProgress) {
        return new PixivImageTransferObserver() {
            private int reportedPercent = -1;
            @Override
            public void checkCancelled() {
                ensureNotCancelled(status);
            }

            @Override
            public void onContentLength(long contentLength) {
                if (status != null) {
                    status.setCoverTotalBytes(contentLength);
                    reportedPercent = -1;
                    onBytesTransferred(0);
                }
            }

            @Override
            public void onBytesTransferred(long transferredBytes) {
                if (status != null) {
                    status.setCoverDownloadedBytes(transferredBytes);
                    long total = status.getCoverTotalBytes();
                    if (total <= 0 || transferredBytes < 0 || transferredBytes > total) return;
                    int percent = (int) (100.0 * transferredBytes / total);
                    if (percent != reportedPercent) {
                        reportedPercent = percent;
                        reportProgress.accept(new DownloadTaskProgress(DownloadTaskProgress.Unit.BYTES, transferredBytes, total));
                    }
                }
            }
        };
    }

    private PixivImageTransferObserver cancellationObserver(NovelDownloadStatus status) {
        return new PixivImageTransferObserver() {
            @Override
            public void checkCancelled() {
                ensureNotCancelled(status);
            }
        };
    }

    private String downloadImageWithinBudget(URI source, URI referer, Path targetStem, String cookie,
                                             PixivImageTransferObserver delegate,
                                             AtomicLong remainingImageBytes) throws IOException {
        long maximumBytes = Math.min(PixivImageTransferObserver.MAX_IMAGE_BYTES, remainingImageBytes.get());
        if (maximumBytes <= 0) {
            return null;
        }
        AtomicLong transferredBytes = new AtomicLong();
        try {
            return pixivImageDownloader.downloadImage(
                    source, referer, targetStem, cookie, new PixivImageTransferObserver() {
                @Override
                public long maximumBytes() {
                    return maximumBytes;
                }

                @Override
                public void checkCancelled() {
                    delegate.checkCancelled();
                }

                @Override
                public void onContentLength(long contentLength) {
                    delegate.onContentLength(contentLength);
                }

                @Override
                public void onBytesTransferred(long transferred) {
                    transferredBytes.set(transferred);
                    delegate.onBytesTransferred(transferred);
                }
            });
        } finally {
            remainingImageBytes.updateAndGet(
                    remaining -> Math.max(0L, remaining - transferredBytes.get()));
        }
    }

    private void ensureNotCancelled(NovelDownloadStatus status) {
        database.requireAvailable();
        if (top.sywyar.pixivdownload.core.download.DownloadCancellation.requested() || status != null && status.isCancelled()) {
            throw new CancellationException(messages.get("download.cancelled"));
        }
    }
}
