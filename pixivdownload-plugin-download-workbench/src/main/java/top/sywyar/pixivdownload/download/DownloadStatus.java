package top.sywyar.pixivdownload.download;

import top.sywyar.pixivdownload.core.download.DownloadProgressBudget;

import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import top.sywyar.pixivdownload.core.asset.storage.WorkUploadProgress;
import lombok.Data;
import top.sywyar.pixivdownload.core.work.WorkActionResult;

@Data
public class DownloadStatus {
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private final DownloadProgressBudget overall = new DownloadProgressBudget();
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private final java.util.Map<Integer, PageBudget> pages = new java.util.HashMap<>();
    record PageBudget(DownloadProgressBudget transfer, DownloadProgressBudget output, DownloadProgressBudget store) {}
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private DownloadProgressBudget publication, verification, metadata, actions, indexing;

    synchronized void plan(java.util.Set<Integer> selected, int pageCount, boolean whole, boolean hasActions) {
        int count = selected.isEmpty() ? pageCount : selected.size();
        int total = count * 13 + 3 + (hasActions ? 1 : 0);
        for (int i = 0; i < pageCount; i++) {
            if (!selected.isEmpty() && !selected.contains(i)) continue;
            pages.put(i + 1, new PageBudget(overall.child(4, total), overall.child(2, total),
                    overall.child(whole ? 0 : 5, total)));
        }
        publication = overall.child(whole ? 5 * count : 0, total);
        verification = overall.child(count, total);
        indexing = overall.child(count, total);
        metadata = overall.child(3, total);
        actions = overall.child(hasActions ? 1 : 0, total);
    }

    PageBudget page(int number) { return pages.get(number); }
    DownloadProgressBudget publication() { return publication; }
    DownloadProgressBudget verification() { return verification; }
    DownloadProgressBudget metadata() { return metadata; }
    DownloadProgressBudget actions() { return actions; }
    DownloadProgressBudget indexing() { return indexing; }

    void finishPage(int number) {
        var page = page(number);
        if (page == null) return;
        page.transfer().finish();
        page.output().finish();
        page.store().finish();
    }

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
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean transientNetworkFailure;
    private String errorMessageKey;
    private Object[] errorMessageArgs = new Object[0];
    private String folderName;
    private String downloadPath;
    private int successCount;
    private int failedCount;
    private WorkActionResult bookmarkResult;
    private WorkActionResult collectionResult;
    private volatile UgoiraProgress ugoiraProgress;
    private ImageDownloadProgress imageProgress;
    private volatile WorkUploadProgress uploadProgress;
    private volatile DownloadStepProgress providerStep;
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private final java.util.Map<Integer, ImageDownloadProgress> processingImages = new java.util.TreeMap<>();

    @lombok.Getter(lombok.AccessLevel.NONE)
    private final java.util.SortedMap<Integer, DownloadStepProgress> pageSteps = new java.util.TreeMap<>();

    synchronized void updatePageStep(int number, DownloadStepProgress step) {
        if (step == null) pageSteps.remove(number);
        else pageSteps.put(number, step);
    }

    synchronized DownloadStepProgress measuredStep() {
        if (providerStep != null) return providerStep;
        if (!pageSteps.isEmpty()) return pageSteps.get(pageSteps.firstKey());
        if (ugoiraProgress != null) return ugoiraProgress.step();
        if (imageProgress != null) return imageProgress.step();
        if (!processingImages.isEmpty()) return processingImages.values().iterator().next().step();
        return null;
    }

    public synchronized DownloadStepProgress currentStep() {
        var step = measuredStep();
        if (step != null) return step;
        return downloadedCount >= totalImages && totalImages > 0
                ? DownloadStepProgress.stage("batch-alt", "queue.step.waiting")
                : DownloadStepProgress.stage("batch", "queue.stage.preparing");
    }

    public synchronized int overallPercent() {
        if (completed && !failed && !cancelled) return 100;
        return Math.min(99, overall.percent());
    }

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
        if (progress != null && progress.getImageNumber() != null && page(progress.getImageNumber()) != null)
            page(progress.getImageNumber()).transfer().measure(progress.pageUnits(), 1);
        imageProgress = progress == null ? null : progress.toBuilder().processing(null).build();
    }

    synchronized void updateProcessingImage(int number, ImageDownloadProgress progress) {
        if (progress == null) processingImages.remove(number);
        else {
            processingImages.put(number, progress);
            var page = page(number);
            if (page != null) {
                page.transfer().finish();
                page.output().measure(progress.pageUnits() - 1, 1);
            }
        }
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
