package top.sywyar.pixivdownload.novel.download;

import top.sywyar.pixivdownload.core.download.DownloadProgressBudget;

import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import top.sywyar.pixivdownload.core.asset.storage.WorkUploadProgress;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure;
import lombok.Data;
import lombok.AccessLevel;
import lombok.Setter;
import top.sywyar.pixivdownload.core.work.WorkActionResult;

@Data
public class NovelDownloadStatus {
    private String scheduleRunIdentity;
    private volatile String errorCode;
    @Setter(AccessLevel.NONE)
    private ScheduledFailure storageFailure;
    private String errorMessageKey;
    private Object[] errorMessageArgs = new Object[0];
    private Long novelId;
    private String title;
    private String ownerUuid;
    private String format;
    @Setter(AccessLevel.NONE)
    private volatile State state = new State("pending", false, false, false, null);
    private String downloadPath;
    /** 内嵌图片总数（本次需下载的占位符数量）；无内嵌图时为 0。 */
    private volatile int embeddedTotal;
    /** 已处理的内嵌图片数量（无论成功失败都计入，用于进度展示）。 */
    private volatile int embeddedDone;
    /** 封面图片总字节数（来自上游 Content-Length）；未知时为 0。 */
    private volatile long coverTotalBytes;
    /** 封面图片已下载字节数，用于流式进度条。 */
    private volatile long coverDownloadedBytes;
    private volatile WorkUploadProgress uploadProgress;
    private volatile DownloadStepProgress providerStep;
    private WorkActionResult bookmarkResult;
    private WorkActionResult collectionResult;

    public NovelDownloadStatus(Long novelId, String title, String format, String ownerUuid) {
        this.novelId = novelId;
        this.title = title;
        this.ownerUuid = ownerUuid;
        this.format = format;
    }

    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private final DownloadProgressBudget overall = new DownloadProgressBudget();
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private final java.util.Map<String, DownloadProgressBudget> stages = new java.util.HashMap<>();

    void plan(boolean images, boolean cover, boolean bookmark, boolean collection) {
        var weights = java.util.Map.of("preparing", 1, "downloading-images", images ? 4 : 0,
                "downloading-cover", cover ? 3 : 0, "writing", 2, "saving", 7, "metadata", 1,
                "bookmarking", bookmark ? 1 : 0, "collecting", collection ? 1 : 0);
        int total = weights.values().stream().mapToInt(Integer::intValue).sum();
        weights.forEach((stage, weight) -> stages.put(stage, overall.child(weight, total)));
    }

    DownloadProgressBudget publication() { return stages.get("saving"); }

    public record State(String stage, boolean completed, boolean failed, boolean cancelled, String errorMessage) {}

    public synchronized DownloadStepProgress currentStep() {
        if (providerStep != null) return providerStep;
        String stage = state.stage();
        if ("downloading-images".equals(stage))
            return new DownloadStepProgress("novel", "queue.novel-images.label", null, DownloadStepProgress.Unit.COUNT,
                    embeddedDone, embeddedTotal);
        if ("downloading-cover".equals(stage))
            return new DownloadStepProgress("novel", "queue.novel-cover.label", null, DownloadStepProgress.Unit.BYTES,
                    coverDownloadedBytes, coverTotalBytes >= coverDownloadedBytes ? coverTotalBytes : 0);
        if ("writing".equals(stage))
            return new DownloadStepProgress("novel", "queue.stage.writing",
                    format == null ? null : format.toUpperCase(java.util.Locale.ROOT), DownloadStepProgress.Unit.COUNT, 0, 0);
        return DownloadStepProgress.stage("novel", "queue.stage." + stage);
    }

    public synchronized int overallPercent() {
        if (state.completed() && !state.failed() && !state.cancelled()) return 100;
        var stage = stages.get(state.stage());
        if (stage != null) {
            if ("downloading-images".equals(state.stage())) stage.measure(embeddedDone, embeddedTotal);
            if ("downloading-cover".equals(state.stage()) && coverDownloadedBytes <= coverTotalBytes)
                stage.measure(coverDownloadedBytes, coverTotalBytes);
        }
        return Math.min(99, overall.percent());
    }

    public synchronized void setStage(String stage) {
        if (!state.completed() && !stage.equals(state.stage())) {
            var previous = stages.get(state.stage());
            if (previous != null) previous.finish();
        }
        if (!state.completed()) state = new State(stage, false, false, false, null);
    }

    public synchronized void complete() {
        if (!state.cancelled()) state = new State("completed", true, false, false, null);
    }

    synchronized void failStorage(WorkStorageUnavailableException unavailable) {
        if (state.cancelled()) return;
        storageFailure = storageFailure(unavailable);
        errorCode = storageFailure.code();
        errorMessageKey = errorCode;
        fail(null);
    }

    public static ScheduledFailure storageFailure(WorkStorageUnavailableException unavailable) {
        var category = unavailable.isTransientNetworkFailure()
                ? ScheduledFailure.Category.RETRYABLE_NETWORK : ScheduledFailure.Category.ACCESS_UNAVAILABLE;
        return new ScheduledFailure(category, unavailable.reason().messageKey(), 0L);
    }

    public synchronized void fail(String errorMessage) {
        if (!state.cancelled()) state = new State(state.stage(), true, true, false, errorMessage);
    }

    public synchronized void cancel(String errorMessage) {
        state = new State("cancelled", true, false, true, errorMessage);
    }

    public boolean isCancelled() {
        return state.cancelled();
    }

    public boolean isCompleted() {
        return state.completed();
    }

    public boolean isFailed() {
        return state.failed();
    }

    public String getStage() {
        return state.stage();
    }

    public String getErrorMessage() {
        return state.errorMessage();
    }

    /** 请求边界按当前语言展开错误，下载状态只持有受控 key 和参数。 */
    public String errorMessage(top.sywyar.pixivdownload.i18n.MessageResolver messages) {
        return errorMessageKey == null ? state.errorMessage() : messages.get(errorMessageKey, errorMessageArgs);
    }
}
