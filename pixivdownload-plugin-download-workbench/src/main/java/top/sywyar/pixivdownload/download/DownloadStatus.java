package top.sywyar.pixivdownload.download;

import top.sywyar.pixivdownload.core.asset.storage.WorkUploadProgress;
import lombok.Data;
import top.sywyar.pixivdownload.core.work.WorkActionResult;

@Data
public class DownloadStatus {
    private String scheduleRunIdentity;
    private Long artworkId;
    private String title;
    private java.util.Map<String, String> presentationAttributes = java.util.Map.of();
    private String ownerUuid;
    private int totalImages;
    private volatile int downloadedCount;
    private int currentImageIndex;
    private boolean completed;
    private boolean failed;
    private volatile boolean cancelled;
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private boolean replacementCommitting;
    private String errorMessage;
    private String errorCode;
    private String errorMessageKey;
    private Object[] errorMessageArgs = new Object[0];
    private String folderName;
    private String downloadPath;
    private int successCount;
    private int failedCount;
    private WorkActionResult bookmarkResult;
    private WorkActionResult collectionResult;
    private UgoiraProgress ugoiraProgress;
    private ImageDownloadProgress imageProgress;
    private volatile WorkUploadProgress uploadProgress;
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private final java.util.Map<Integer, ImageDownloadProgress> processingImages = new java.util.TreeMap<>();

    synchronized boolean requestCancellation() {
        if (replacementCommitting) return false;
        cancelled = true;
        return true;
    }

    // 文件事务回调结束后即可提交，此后的取消不能把已发布的版本报告成取消。
    synchronized void beginReplacementCommit() {
        if (cancelled || Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
        replacementCommitting = true;
    }

    public synchronized ImageDownloadProgress getImageProgress() {
        if (processingImages.isEmpty()) return imageProgress;
        return (imageProgress == null ? ImageDownloadProgress.builder().phase("processing") : imageProgress.toBuilder())
                .processing(java.util.List.copyOf(processingImages.values())).build();
    }

    public synchronized void setImageProgress(ImageDownloadProgress progress) {
        imageProgress = progress == null ? null : progress.toBuilder().processing(null).build();
    }

    synchronized void updateProcessingImage(int number, ImageDownloadProgress progress) {
        if (progress == null) processingImages.remove(number);
        else processingImages.put(number, progress);
    }

    public DownloadStatus(Long artworkId, String title, int totalImages) {
        this(artworkId, title, totalImages, null);
    }

    public DownloadStatus(Long artworkId, String title, int totalImages, String ownerUuid) {
        this.artworkId = artworkId;
        this.title = title;
        this.ownerUuid = ownerUuid;
        this.totalImages = totalImages;
        this.downloadedCount = 0;
        this.currentImageIndex = -1;
        this.completed = false;
        this.failed = false;
        this.cancelled = false;
    }

    // 计算进度百分比
    public double getProgressPercentage() {
        if (totalImages == 0) return 0;
        return (double) downloadedCount / totalImages * 100;
    }

    public String getStatusMessageCode() {
        if (cancelled) return "download.status.cancelled";
        if (failed) return "download.status.failed";
        if (completed) return "download.status.completed";
        if (currentImageIndex >= 0) return "download.status.in-progress";
        return "download.status.pending";
    }

    public Object[] getStatusMessageArgs() {
        if (failed) {
            return new Object[]{errorMessage == null ? "" : errorMessage};
        }
        if (completed) {
            return new Object[]{String.valueOf(successCount), String.valueOf(totalImages)};
        }
        if (currentImageIndex >= 0) {
            return new Object[]{String.valueOf(currentImageIndex + 1), String.valueOf(totalImages)};
        }
        return new Object[0];
    }

    /** 在请求或订阅语言下展开受控错误，任务本身保留 key 和参数。 */
    public Object[] getStatusMessageArgs(top.sywyar.pixivdownload.i18n.MessageResolver messages, java.util.Locale locale) {
        return failed && errorMessageKey != null
                ? new Object[]{messages.get(locale, errorMessageKey, errorMessageArgs)} : getStatusMessageArgs();
    }
}
